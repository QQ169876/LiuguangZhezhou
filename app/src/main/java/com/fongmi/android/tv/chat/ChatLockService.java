package com.fongmi.android.tv.chat;

import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

/**
 * 锁屏语音键的「后台常驻」形态（仅手机端在 AndroidManifest 里注册；默认不启用）。
 *
 * 本 APP 的交流只是辅助功能，大部分人不需要它常驻后台、更不需要开机自启，所以默认走
 * 「仅 APP 运行期间有效」模式：ChatLockWake.attachInProcess() 把亮屏接收器注册在
 * Application 上，不启任何 Service、不弹常驻通知、进程被回收即失效，重启后手动打开一次 APP 即可。
 * 只有用户显式打开「后台常驻服务」时，才由这里的前台服务持有亮屏接收器，做到任何时刻亮屏都能弹。
 * 开机自启另有独立开关，且只有常驻服务也开时才启用 ChatLockBootReceiver 组件。
 *
 * 为什么常驻形态必须是前台服务：ACTION_SCREEN_ON / ACTION_SCREEN_OFF 是只保护广播，
 * 清单里静态注册收不到，只能由活着的组件动态注册；要「一直在线」就得让这个组件一直活着。
 *
 * 为什么用「全屏 Intent 通知」拉页面：安卓 10（API 29）起限制后台启动 Activity，
 * setFullScreenIntent 是系统留给来电 / 闹钟这类「锁屏上必须立刻出现」场景的合法豁免路径，
 * 由 ChatLockWake 统一实现，两种模式共用。项目里 SYSTEM_ALERT_WINDOW 已明确移除，不走悬浮窗。
 *
 * 服务本身不碰麦克风：录音发生在前台的 ChatLockActivity 里，所以前台服务类型用
 * specialUse（配 manifest 的 PROPERTY_SPECIAL_USE_FGS_SUBTYPE 说明）而不是 microphone，
 * 避免安卓 14 对 microphone 类型前台服务「必须在服务里真用麦克风」的合规检查。
 */
public class ChatLockService extends Service {

    private static final String TAG = "ChatLock";
    public static final String ACTION_STOP = "com.fongmi.android.tv.chat.lock.STOP";

    private static volatile boolean running;
    private BroadcastReceiver screen;
    private boolean registered;

    public static boolean isRunning() {
        return running;
    }

    /**
     * 按当前三个开关对齐运行状态：冷启动、交流设置保存、开机广播、低配模式变动都调这里，幂等。
     *
     * 总开关 / 自动播报关  → 什么都停：撤通知、收起锁屏页、停服务、卸载进程内监听、禁用开机组件。
     * 总开关开 + 常驻关    → 不启 Service，只挂进程内亮屏监听（默认形态，不常驻、不自启）。
     * 总开关开 + 常驻开    → 启前台服务持有亮屏监听，卸载进程内监听避免重复弹。
     */
    public static void sync(Context context) {
        if (!Util.isMobile()) return;
        Context app = context.getApplicationContext();
        // CrashActivity 跑在 :error_activity 独立进程，那个进程也会走 App.onCreate。
        // 由它去 startForegroundService 会把主进程重新拉起来（崩了之后不该立刻全套复活），
        // 所以只有主进程才允许启停锁屏服务。开机广播 / 设置页 / 低配模式开关都在主进程，不受影响。
        if (!isMainProcess(app)) return;

        boolean enabled = ChatConfig.lockVoice() && ChatConfig.autoPlayVoice() && LowSpec.chat();
        boolean stay = enabled && ChatConfig.lockForeground();
        Intent service = new Intent(app, ChatLockService.class);
        try {
            if (stay) {
                ChatLockWake.detachInProcess(app);
                ContextCompat.startForegroundService(app, service);
            } else if (enabled) {
                app.stopService(service);
                ChatLockWake.attachInProcess(app);
            } else {
                ChatLockWake.detachInProcess(app);
                ChatLockActivity.finishIfShowing();
                ChatLockWake.cancel(app);
                app.stopService(service);
            }
            // 开机自启只有「常驻服务」也开时才有意义，否则系统层面彻底禁用这个组件，
            // 开机阶段连广播都不会拉起本 APP，最贴合「大部分人不需要开机启动」。
            boolean boot = stay && ChatConfig.lockBoot();
            ChatLockBootReceiver.setEnabled(app, boot);
            DebugLog.d(TAG, "sync 锁屏键=" + enabled + " 常驻=" + stay + " 开机=" + boot);
        } catch (Throwable e) {
            // 安卓 12+ 限制后台启动前台服务；开机广播等场景若被拦，下次进设置页 / 冷启动会补上
            DebugLog.d(TAG, "sync 失败 " + e.getClass().getSimpleName() + " " + e.getMessage());
        }
    }

    /** 主进程判断：只认默认进程名，带 ":" 的独立进程（如 :error_activity）一律跳过 */
    private static boolean isMainProcess(Context context) {
        try {
            String name;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                name = android.app.Application.getProcessName();
            } else {
                name = null;
                android.app.ActivityManager am = (android.app.ActivityManager) context.getSystemService(Context.ACTIVITY_SERVICE);
                if (am != null) {
                    int pid = android.os.Process.myPid();
                    for (android.app.ActivityManager.RunningAppProcessInfo info : am.getRunningAppProcesses()) {
                        if (info != null && info.pid == pid) { name = info.processName; break; }
                    }
                }
            }
            return name == null || !name.contains(":");
        } catch (Throwable e) {
            return true;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // 趁服务刚起来就把前台通知打出去：startForegroundService 后 5 秒内不进前台会被系统直接带走。
        // 手动建一次渠道，防止进程被杀后冷启动时渠道还没建好。
        try {
            Notify.createChannel();
        } catch (Throwable ignored) {
        }
        try {
            ServiceCompat.startForeground(this, Notify.CHAT_LOCK_FG_ID, buildForeground(this),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } catch (Throwable e) {
            DebugLog.d(TAG, "带类型进前台失败：" + e);
            try {
                startForeground(Notify.CHAT_LOCK_FG_ID, buildForeground(this));
            } catch (Throwable e2) {
                DebugLog.d(TAG, "进前台彻底失败：" + e2);
                stopSelf();
                return;
            }
        }
        // 配置可能在服务被系统重启的间隙里改过（用户关掉了常驻）：立刻自我了断，不注册监听
        if (!ChatConfig.lockVoice() || !ChatConfig.lockForeground() || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) {
            DebugLog.d(TAG, "开关已关，服务不再持有亮屏监听");
            stopSelf();
            return;
        }
        running = true;
        registerScreen();
        DebugLog.d(TAG, "常驻服务已启动 频道=" + ChatConfig.channel());
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!Util.isMobile() || !ChatConfig.lockVoice() || !ChatConfig.lockForeground()
                || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            ChatConfig.lockVoice(false);
            ChatLockWake.cancel(this);
            ChatLockActivity.finishIfShowing();
            ChatLockBootReceiver.setEnabled(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            NotificationManagerCompat.from(this).notify(Notify.CHAT_LOCK_FG_ID, buildForeground(this));
        } catch (Throwable ignored) {
        }
        return START_STICKY;
    }

    /** 亮屏 / 熄屏 / 解锁：与「仅 APP 运行期间」模式共用同一个接收器实现 */
    private void registerScreen() {
        screen = ChatLockWake.receiver();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screen, ChatLockWake.filter(), Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(screen, ChatLockWake.filter());
            }
            registered = true;
        } catch (Throwable e) {
            DebugLog.d(TAG, "亮屏广播注册失败 " + e);
        }
    }

    /**
     * 常驻通知：低重要性静默，点进「交流模块主页面」，附带「关闭」动作，不用进设置页也能停。
     *
     * 2026-12-03 马先生反馈：点这条通知以前落到了交流设置页（ChatSettingActivity），
     * 要看消息 / 说话还得再退一步，改成直接进 ChatActivity。
     *
     * 频道不写进 Intent 是有意的：常驻通知可能在较早前刷新过、显示的是当时的频道，
     * 固化进 Intent 会把已经切到别的频道的用户强切回旧频道。ChatActivity 进页时
     * restoreChannel() / onEnterForeground() 都实时读 ChatConfig.channel()，落在的正是
     * 当前所选频道，也就是通知上「· 频道 xxx」那一个；复用已有页面时 onNewIntent 也会
     * 走 onEnterForeground() 重新对齐，所以对得上。
     */
    static android.app.Notification buildForeground(Context ctx) {
        String channel = ChatConfig.channel();
        int unread = ChatLockSignal.total();
        Intent open = new Intent(ctx, ChatActivity.class);
        // 与首页图标 / 消息通知 / 锁屏媒体卡片进交流页同一套规则：复用已有页面、不叠栈、
        // 不清掉返回栈（不用 CLEAR_TOP，播放页 / 首页不会被抹掉）。从服务发通知点进来必须带 NEW_TASK。
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        // 换 requestCode：目标从设置页改成交流页后，避免个别 ROM 缓存住旧的 PendingIntent
        PendingIntent content = PendingIntent.getActivity(ctx, 4, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent stop = new Intent(ctx, ChatLockService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(ctx, 2, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new NotificationCompat.Builder(ctx, Notify.CHAT_LOCK_FG)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("锁屏语音键已开启")
                .setContentText((TextUtils.isEmpty(channel) ? "点亮屏幕即可按住说话 · 未选择频道" : "点亮屏幕即可按住说话 · 频道 " + channel)
                        + (unread > 0 ? " · " + unread + " 条新消息" : ""))
                .setContentIntent(content)
                .addAction(R.drawable.ic_chat_voice, "关闭锁屏语音键", stopPi)
                .setOngoing(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setSound(null)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (registered && screen != null) {
            try {
                unregisterReceiver(screen);
            } catch (Throwable ignored) {
            }
        }
        ChatLockWake.cancel(this);
        DebugLog.d(TAG, "常驻服务已停止");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
