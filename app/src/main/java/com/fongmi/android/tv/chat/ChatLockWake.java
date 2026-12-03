package com.fongmi.android.tv.chat;

import android.app.KeyguardManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

/**
 * 亮屏 → 拉起锁屏语音页的公共逻辑，两种监听模式共用：
 *
 * ① 常驻模式：ChatLockService（前台服务）持有 receiver() 返回的动态接收器；
 * ② 仅 APP 运行期间模式：attachInProcess() 把同一个接收器注册在 Application 上，
 *    进程活着就有效、被系统回收即失效，不启 Service、不弹常驻通知、不占开机启动。
 *
 * ACTION_SCREEN_ON / SCREEN_OFF / USER_PRESENT 是只保护广播，清单里静态注册收不到，
 * 只能由活着的组件动态注册 —— 这正是「要不要常驻」的区别所在：常驻服务让这个组件一直活着，
 * 进程内模式则只在 APP 自己还在时活着。
 *
 * 全屏 Intent 通知是两种模式共用的拉起方式：安卓 10 起限制后台启动 Activity，
 * setFullScreenIntent 是系统留给「锁屏上必须立刻出现」场景的合法豁免路径。
 */
public final class ChatLockWake {

    private static final String TAG = "ChatLock";
    private static final Object LOCK = new Object();
    private static BroadcastReceiver inProcess;
    private static boolean inProcessRegistered;

    private ChatLockWake() {
    }

    /** 服务模式也要用同一组 action，故对包内公开 */
    public static IntentFilter filter() {
        IntentFilter f = new IntentFilter();
        f.addAction(Intent.ACTION_SCREEN_ON);
        f.addAction(Intent.ACTION_SCREEN_OFF);
        f.addAction(Intent.ACTION_USER_PRESENT);
        return f;
    }

    /** 亮屏 / 熄屏 / 解锁：这三个动作决定锁屏页何时出现、何时收起 */
    public static BroadcastReceiver receiver() {
        return new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                String action = intent == null ? null : intent.getAction();
                if (Intent.ACTION_SCREEN_ON.equals(action)) wake(ctx);
                else if (Intent.ACTION_USER_PRESENT.equals(action)) {
                    // 用户已解锁：锁屏页不能继续盖在桌面上，通知也一并撤掉
                    cancel(ctx);
                    ChatLockActivity.finishIfShowing();
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) cancel(ctx);
            }
        };
    }

    /** 点亮屏幕且仍处于锁屏 → 把锁屏语音页拉到锁屏之上 */
    public static void wake(Context ctx) {
        if (ctx == null || !Util.isMobile()) return;
        // onReceive 传进来的可能是 ReceiverRestrictedContext，发通知 / 拉 Activity 统一用 Application，
        // 避免 registerReceiver / startActivity 在受限 Context 上被拒。
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        if (!ChatConfig.lockVoice() || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) return;
        KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null || !km.isKeyguardLocked()) return; // 已解锁就不打扰

        // 常驻模式下顺手把常驻通知里的频道刷新成最新值；进程内模式没有常驻通知，跳过
        if (ChatLockService.isRunning()) {
            try {
                NotificationManagerCompat.from(app).notify(Notify.CHAT_LOCK_FG_ID,
                        ChatLockService.buildForeground(app));
            } catch (Throwable ignored) {
            }
        }

        String channel = ChatConfig.channel();
        int unread = ChatLockSignal.total();
        DebugLog.d(TAG, "亮屏拉起锁屏语音页 频道=" + (TextUtils.isEmpty(channel) ? "未选择" : channel)
                + " 待查看=" + unread + " 常驻=" + ChatLockService.isRunning());

        Intent open = new Intent(app, ChatLockActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
        PendingIntent pi = PendingIntent.getActivity(app, 1, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        NotificationCompat.Builder b = new NotificationCompat.Builder(app, Notify.CHAT_LOCK_WAKE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("锁屏语音")
                .setContentText((TextUtils.isEmpty(channel) ? "按住说话 · 请先选择频道" : "按住说话 · 频道 " + channel)
                        + (unread > 0 ? " · " + unread + " 条新消息" : ""))
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setAutoCancel(true)
                .setSound(null)
                .setVibrate(null)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC);
        try {
            NotificationManagerCompat.from(app).notify(Notify.CHAT_LOCK_WAKE_ID, b.build());
        } catch (Throwable e) {
            // 安卓 13+ 没给 POST_NOTIFICATIONS 时会抛 SecurityException：
            // 交流设置里已引导授权；这里不能因为一条通知把整个服务带崩
            DebugLog.d(TAG, "亮屏通知发送失败 " + e);
        }
        // 部分国产 ROM 上全屏 Intent 会被降级成横幅，再尝试直接拉起一次作为补充；
        // 被后台启动限制拦下也无妨，通知的 contentIntent 仍是兜底入口。
        if (!ChatLockActivity.isShowing()) {
            try {
                app.startActivity(open);
            } catch (Throwable e) {
                // 安卓 10+ 后台启动 Activity 被拦、部分 ROM 不给「后台弹出界面」时会走到这里。
                // 以前直接吞掉，日志里只看到「亮屏拉起」却没有 ChatLockActivity onCreate，无法区分
                // 是系统拦了还是用户立刻解锁；留一条诊断，下次看日志就能定位。
                DebugLog.d(TAG, "亮屏直接拉起被系统拦截 " + e);
            }
        }
    }

    public static void cancel(Context ctx) {
        if (ctx == null) return;
        try {
            Context app = ctx.getApplicationContext();
            NotificationManagerCompat.from(app == null ? ctx : app).cancel(Notify.CHAT_LOCK_WAKE_ID);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 「仅 APP 运行期间有效」模式：把亮屏监听挂在 Application 上。
     * 动态注册的接收器不会把进程拉起来，进程被系统回收就自动失效 —— 这正是「不常驻」的语义。
     */
    public static void attachInProcess(Context app) {
        synchronized (LOCK) {
            if (inProcessRegistered) return;
            BroadcastReceiver r = receiver();
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    app.registerReceiver(r, filter(), Context.RECEIVER_NOT_EXPORTED);
                } else {
                    app.registerReceiver(r, filter());
                }
                inProcess = r;
                inProcessRegistered = true;
                DebugLog.d(TAG, "进程内亮屏监听已挂载（非常驻模式）");
            } catch (Throwable e) {
                DebugLog.d(TAG, "进程内亮屏监听注册失败 " + e);
            }
        }
    }

    /** 切到常驻模式 / 关闭总开关时卸载，避免两个接收器同时监听导致重复弹通知 */
    public static void detachInProcess(Context app) {
        synchronized (LOCK) {
            if (!inProcessRegistered) return;
            try {
                app.unregisterReceiver(inProcess);
            } catch (Throwable ignored) {
            }
            inProcess = null;
            inProcessRegistered = false;
            cancel(app);
            DebugLog.d(TAG, "进程内亮屏监听已卸载");
        }
    }
}
