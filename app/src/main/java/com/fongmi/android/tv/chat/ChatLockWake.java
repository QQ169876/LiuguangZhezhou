package com.fongmi.android.tv.chat;

import android.app.ActivityOptions;
import android.app.KeyguardManager;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.PowerManager;
import android.text.TextUtils;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * 亮屏 → 拉起锁屏语音页的公共逻辑，两种监听模式共用：
 *
 * ① 常驻模式：ChatLockService（前台服务）持有 receiver() 返回的动态接收器；
 * ② 仅 APP 运行期间模式：attachInProcess() 把同一个接收器注册在 Application 上，
 *    进程活着就有效、被系统回收即失效，不启 Service、不弹常驻通知、不占开机启动。
 *
 * ACTION_SCREEN_ON / SCREEN_OFF / USER_PRESENT 是只保护广播，清单里静态注册收不到，
 * 只能由活着的组件动态注册 —— 这正是「要不要常驻」的区别所在。
 *
 * 为什么 5.6.211 上「有些时候锁屏页拉不起来」（2026-12-03 马先生反馈，日志实测 70 次亮屏只有
 * 13 次弹出页面，且一条「被系统拦截」日志都没有）：
 *  1) ACTION_SCREEN_ON 到达时屏幕已经点亮，系统会把 fullScreenIntent 降级成横幅，不自动启动 Activity；
 *  2) 从后台广播里直接 startActivity 会被安卓 10+ 的后台启动 Activity 限制「静默拒绝」——
 *     不抛异常，所以 catch 里的诊断永远不打印，日志上就只看到「亮屏拉起」却没有 onCreate；
 *  3) ChatLockActivity.isShowing() 以前只看「实例还在不在」，熄屏 onStop 后仍返回 true，
 *     于是 wake() 误以为页面还盖在锁屏上，连 startActivity 都跳过了；
 *  4) 安卓 14 起 USE_FULL_SCREEN_INTENT 默认不授予非通话类应用，小米还有「后台弹出界面」开关。
 *
 * 修复（5.6.212）：
 *  · isShowing() 改成「真的处于 resumed」语义，熄屏后不会误判；
 *  · 每次亮屏先 cancel 再 notify 同一个通知 id，让系统重新评估 fullScreenIntent；
 *  · 650ms 后校验页面是否真的起来，没起来再兜底一次，并把权限 / 渠道状态写进日志，
 *    下次看日志就能一眼分清是权限没给、渠道被降级，还是 ROM 拦了后台弹窗。
 *
 * 5.6.212 的回归与修正（2026-12-04 马先生反馈「彻底拉不起来」，日志实测每次亮屏必崩）：
 *  · 当时为了绕开后台启动限制，把 setPendingIntentBackgroundActivityStartMode 的
 *    ActivityOptions 塞进了 PendingIntent.getActivity() 的【创建】参数。系统明确不允许：
 *    IllegalArgumentException: pendingIntentBackgroundActivityStartMode must not be set
 *    when creating a PendingIntent。亮屏广播接收器直接抛异常，通知没发、页面没拉、校验没跑，
 *    CrashGuard 兜成 swallow:main-app（APP 不崩，但锁屏页永远起不来）。
 *  · 这个 mode 只能放在【发送】PendingIntent 时的 options 里，见 launch()。
 *  · 创建 PendingIntent 一律用普通 immutable PI，且整段兜住异常；创建失败也只降级，
 *    绝不再让 SCREEN_ON 广播把功能带崩。日志同时证实 canUseFullScreenIntent=已允许、
 *    渠道 importance=4，所以只要不崩，全屏通知这条官方豁免路径本来就能把页面拉起来。
 *
 * 5.6.214 的「有时能拉起来、有时拉不起来」收尾（2026-12-04 马先生反馈，查 AOSP / 小米资料）：
 *  · 系统只在判定「锁屏 / 息屏」时才把 fullScreenIntent 真启页面；亮屏广播到达瞬间判成
 *    「已点亮 / 已解锁」就只给横幅。且 ACTION_SCREEN_ON 与 isKeyguardLocked() 存在竞态，
 *    亮屏那一瞬可能短暂返回 false，旧代码一次判定就 return，整条链路一步都不跑。
 *  · 现改为：亮屏瞬间判到「没锁屏」不立刻放弃，350ms 后复判一次；同时用一条 2.5 秒的
 *    WakeLock（ACQUIRE_CAUSES_WAKEUP）把亮屏状态坐实，避免拉起过程中屏幕又灭。
 *  · 原来只有 800ms 一次兜底，失败就没机会了。改成 400/1100/2500ms 三次阶梯重试，
 *    每次重新撤旧通知再发 + 重新拉起；页面一起来立即停，解锁 / 熄屏 / 又一次亮屏
 *    用会话序号作废全部待跑回调，不会在桌面乱弹。
 *  · 诊断日志补上 keyguard 判定与屏幕亮灭状态，下轮巡检能一眼分清是权限、渠道还是 ROM 拦截。
 *  仅手机端生效：入口 Util.isMobile() 门禁，TV 清单不注册任何亮屏组件。
 */
public final class ChatLockWake {

    private static final String TAG = "ChatLock";
    private static final Object LOCK = new Object();
    private static BroadcastReceiver inProcess;
    private static boolean inProcessRegistered;
    /** 每次亮屏 / 解锁 / 熄屏都递增：让旧的延迟复判与阶梯重试回调自动作废 */
    private static final AtomicInteger WAKE_SEQ = new AtomicInteger();
    /** 阶梯校验时点（相对上一次的间隔由调用方换算） */
    private static final long[] RETRY_DELAYS = {400, 1100, 2500};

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
                    // 用户已解锁：作废所有待跑的拉起回调，锁屏页不能继续盖在桌面上，通知一并撤掉
                    WAKE_SEQ.incrementAndGet();
                    cancel(ctx);
                    ChatLockActivity.finishIfShowing();
                } else if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    WAKE_SEQ.incrementAndGet();
                    cancel(ctx);
                }
            }
        };
    }

    /** 点亮屏幕且仍处于锁屏 → 把锁屏语音页拉到锁屏之上 */
    public static void wake(Context ctx) {
        if (ctx == null || !Util.isMobile()) return;
        // onReceive 传进来的可能是 ReceiverRestrictedContext，发通知 / 拉 Activity 统一用 Application
        Context base = ctx.getApplicationContext();
        final Context app = base == null ? ctx : base;
        if (!ChatConfig.lockVoice() || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) return;
        final int seq = WAKE_SEQ.incrementAndGet();
        KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
        if (km == null) return;
        if (!keyguardActive(km)) {
            // 亮屏广播那一瞬 keyguard 状态可能还没稳定（三星 / vivo / 小米都有公开案例），
            // 旧代码一次判定就 return，整条链路一步不跑 —— 这正是「有时拉不起来」的一个来源。
            DebugLog.d(TAG, "亮屏瞬间锁屏状态未就绪，延迟复判");
            App.post(() -> {
                if (seq != WAKE_SEQ.get()) return; // 期间已解锁 / 熄屏 / 又亮了一次屏
                KeyguardManager again = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
                if (again == null || !keyguardActive(again)) {
                    DebugLog.d(TAG, "复判仍未锁屏，放弃拉起 " + envState(app));
                    return;
                }
                beginWake(app, seq);
            }, 350);
            return;
        }
        beginWake(app, seq);
    }

    /** 真正发通知 + 拉页 + 挂阶梯校验；seq 用来作废解锁 / 熄屏 / 新一次亮屏之前的旧回调 */
    private static void beginWake(Context app, int seq) {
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
        boolean foreground = ChatLockActivity.isShowing();
        DebugLog.d(TAG, "亮屏拉起锁屏语音页 频道=" + (TextUtils.isEmpty(channel) ? "未选择" : channel)
                + " 待查看=" + unread + " 常驻=" + ChatLockService.isRunning()
                + " 页面前台=" + foreground + " " + envState(app));

        // 页面本来就盖在锁屏上：不用重复启动，把亮屏通知收掉，别在通知栏留残影
        if (foreground) {
            cancel(app);
            return;
        }

        // 把亮屏状态坐实：亮屏广播到达时系统可能刚要点亮 / 准备再次息屏，
        // 短时 WakeLock 保证这几秒内全屏通知被按「锁屏场景」评估，且拉页过程中屏幕不灭。
        holdScreen(app);

        Intent open = new Intent(app, ChatLockActivity.class);
        // REORDER_TO_FRONT：熄屏后页面只是 onStop、实例还在，把它直接提回栈顶复用，
        // 不重建、不走 onCreate，onResume 里会自己刷新频道与消息。
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_NO_USER_ACTION);
        PendingIntent pi = pendingIntent(app, open);

        NotificationManagerCompat nm = NotificationManagerCompat.from(app);
        try {
            // 关键：同一个 id 直接 notify 属于「更新已有通知」，系统不会重新评估 fullScreenIntent。
            // 先撤再发，才能让它作为一条新通知被系统按「锁屏场景」处理。
            nm.cancel(Notify.CHAT_LOCK_WAKE_ID);
            nm.notify(Notify.CHAT_LOCK_WAKE_ID, buildWake(app, pi, channel, unread));
        } catch (Throwable e) {
            // 安卓 13+ 没给 POST_NOTIFICATIONS 时会抛 SecurityException：
            // 交流设置里已引导授权；这里不能因为一条通知把整个服务带崩
            DebugLog.d(TAG, "亮屏通知发送失败 " + e);
        }

        // 不依赖全屏 Intent 自动弹，主动把页面拉起来（安卓 14+ 走合法豁免路径）
        launch(app, open, pi);

        // 后台启动限制多为「静默拒绝」，不抛异常，所以分几个时点验一次是否真的起来了
        App.post(() -> verifyWake(app, open, pi, channel, unread, seq, 0), RETRY_DELAYS[0]);
    }

    /** 亮屏瞬间 isKeyguardLocked() 可能短暂为 false，加一条受限输入模式辅助判定 */
    private static boolean keyguardActive(KeyguardManager km) {
        try {
            return km.isKeyguardLocked() || km.inKeyguardRestrictedInputMode();
        } catch (Throwable e) {
            try {
                return km.isKeyguardLocked();
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    /** 环境快照：权限、渠道、键盘锁与屏幕亮灭，方便下轮从日志一眼定位 */
    private static String envState(Context app) {
        String kg;
        try {
            KeyguardManager km = (KeyguardManager) app.getSystemService(Context.KEYGUARD_SERVICE);
            kg = km == null ? "未知" : (km.isKeyguardLocked() ? "已锁" :
                    (km.inKeyguardRestrictedInputMode() ? "受限" : "未锁"));
        } catch (Throwable e) {
            kg = "未知";
        }
        String screen = screenInteractive(app) ? "亮屏" : "息屏";
        return "全屏通知=" + fullScreenState(app) + " 亮屏渠道=" + wakeChannelState(app)
                + " 键盘锁=" + kg + " 屏幕=" + screen;
    }

    private static boolean screenInteractive(Context app) {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive(); // 拿不到就当亮着，别把兜底误杀
        } catch (Throwable e) {
            return true;
        }
    }

    /** 每次单独申请、带超时自动释放，不做引用计数、不留静态锁，绝不泄漏 */
    private static void holdScreen(Context app) {
        try {
            PowerManager pm = (PowerManager) app.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            PowerManager.WakeLock wl = pm.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "oktv:ChatLockWake");
            wl.setReferenceCounted(false);
            wl.acquire(2500);
            App.post(() -> {
                try {
                    if (wl.isHeld()) wl.release();
                } catch (Throwable ignored) {
                }
            }, 2600);
        } catch (Throwable e) {
            DebugLog.d(TAG, "亮屏保持唤醒失败（不影响拉起）" + e);
        }
    }

    /**
     * 亮屏通知与拉起共用的 PendingIntent：只做最普通的 immutable PI。
     *
     * 千万别在这里传 ActivityOptions —— 5.6.212 就是把
     * setPendingIntentBackgroundActivityStartMode 塞进 getActivity() 的创建参数，
     * 系统抛 IllegalArgumentException 把 SCREEN_ON 广播打崩，锁屏页彻底拉不起来。
     * 那个 mode 是【发送】时的选项，放在 launch() 里才对。
     */
    private static PendingIntent pendingIntent(Context app, Intent open) {
        try {
            return PendingIntent.getActivity(app, 1, open,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        } catch (Throwable e) {
            // 个别 ROM 对 immutable 有怪癖：退到普通 PI，也绝不让亮屏广播崩
            DebugLog.d(TAG, "亮屏 PendingIntent 创建失败，退普通 PI " + e);
            try {
                return PendingIntent.getActivity(app, 1, open, PendingIntent.FLAG_UPDATE_CURRENT);
            } catch (Throwable e2) {
                DebugLog.d(TAG, "亮屏 PendingIntent 彻底创建失败 " + e2);
                return null;
            }
        }
    }

    private static void launch(Context app, Intent open, PendingIntent pi) {
        // 安卓 14+ 的后台启动豁免：mode 必须放在 send() 的 options 里，不能放在创建 PI 时。
        // 即便这个通道被 ROM 拒绝，也只是回到 startActivity；全屏通知 + 校验兜底仍在。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && pi != null) {
            try {
                ActivityOptions o = ActivityOptions.makeBasic();
                o.setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(app, 0, null, null, null, null, o.toBundle());
                DebugLog.d(TAG, "亮屏拉起：PendingIntent 发送时豁免方式");
                return;
            } catch (Throwable e) {
                DebugLog.d(TAG, "亮屏拉起：豁免方式不可用，回退 startActivity " + e);
            }
        }
        try {
            app.startActivity(open);
            DebugLog.d(TAG, "亮屏拉起：直接 startActivity");
        } catch (Throwable e) {
            // 注意：多数后台启动拦截是静默的，这里不一定会打印；真正结果看 verifyWake。
            DebugLog.d(TAG, "亮屏直接拉起被系统拦截 " + e);
        }
    }

    /**
     * 阶梯校验：页面没起来就重新撤旧通知再发 + 重新拉起，最多三次。
     * 页面一起来立即停；解锁 / 熄屏 / 又一次亮屏会让 seq 变化，旧回调直接作废，不会在桌面乱弹。
     * 不再用单次 isKeyguardLocked() 判死 —— 亮屏瞬间那个值本来就不稳定，容易把兜底误杀。
     */
    private static void verifyWake(Context app, Intent open, PendingIntent pi,
                                   String channel, int unread, int seq, int step) {
        if (seq != WAKE_SEQ.get()) return;
        if (!ChatConfig.lockVoice() || !ChatConfig.autoPlayVoice() || !LowSpec.chat()) return;
        if (ChatLockActivity.isShowing()) {
            DebugLog.d(TAG, "亮屏拉起校验通过：锁屏页已在前台 第" + (step + 1) + "次");
            return;
        }
        if (!screenInteractive(app)) return; // 屏幕又灭了，别再折腾
        DebugLog.d(TAG, "亮屏拉起未生效，第" + (step + 1) + "次兜底重试 " + envState(app));
        holdScreen(app);
        try {
            NotificationManagerCompat nm = NotificationManagerCompat.from(app);
            nm.cancel(Notify.CHAT_LOCK_WAKE_ID);
            nm.notify(Notify.CHAT_LOCK_WAKE_ID, buildWake(app, pi, channel, unread));
        } catch (Throwable e) {
            DebugLog.d(TAG, "亮屏兜底通知发送失败 " + e);
        }
        launch(app, open, pi);
        int next = step + 1;
        if (next < RETRY_DELAYS.length) {
            long delay = RETRY_DELAYS[next] - RETRY_DELAYS[step];
            App.post(() -> verifyWake(app, open, pi, channel, unread, seq, next), delay);
        } else {
            App.post(() -> {
                if (seq != WAKE_SEQ.get() || ChatLockActivity.isShowing()) return;
                DebugLog.d(TAG, "三次兜底后锁屏页仍未生效 " + envState(app));
            }, 600);
        }
    }

    private static android.app.Notification buildWake(Context app, PendingIntent pi, String channel, int unread) {
        return new NotificationCompat.Builder(app, Notify.CHAT_LOCK_WAKE)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("锁屏语音")
                .setContentText((TextUtils.isEmpty(channel) ? "按住说话 · 请先选择频道" : "按住说话 · 频道 " + channel)
                        + (unread > 0 ? " · " + unread + " 条新消息" : ""))
                .setContentIntent(pi)
                .setFullScreenIntent(pi, true)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true) // 三次阶梯重试共用一个 id，别反复弹横幅 / 出声
                .setSound(null)
                .setVibrate(null)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .build();
    }

    /** 安卓 14 起 USE_FULL_SCREEN_INTENT 由用户在「特殊应用权限」里授予，不是声明了就自动给 */
    private static String fullScreenState(Context app) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return "无需(<=33)";
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null ? "未知" : (nm.canUseFullScreenIntent() ? "已允许" : "未允许");
        } catch (Throwable e) {
            return "未知";
        }
    }

    /** 渠道被用户手动降级 / 关闭时，fullScreenIntent 也会被系统忽略，写进日志方便区分 */
    private static String wakeChannelState(Context app) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return "无渠道";
        try {
            NotificationManager nm = (NotificationManager) app.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return "未知";
            NotificationChannel c = nm.getNotificationChannel(Notify.CHAT_LOCK_WAKE);
            if (c == null) return "未创建";
            return "importance=" + c.getImportance();
        } catch (Throwable e) {
            return "未知";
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
