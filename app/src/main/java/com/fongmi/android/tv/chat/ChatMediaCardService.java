package com.fongmi.android.tv.chat;

import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;

/**
 * 锁屏媒体卡片的「临时前台服务」：只在「开始录音 → 语音发送完成」这几秒存在，发完立刻停。
 *
 * 为什么要它：安卓 14+ 不允许后台应用直接用麦克风，从通知按钮点下去属于后台启动，
 * 必须有一个 foregroundServiceType=microphone 的前台服务，且声明 FOREGROUND_SERVICE_MICROPHONE。
 * 通知点击是系统允许启动前台服务的用户操作豁免之一；被拦时 ChatMediaCard 会兜底直接试一次录音，
 * 并把「请解锁后重试」写在卡片上，不会静默失败、也不会偷偷跳去全屏锁屏页。
 *
 * 它绝不是「后台常驻服务」：不注册开机广播、不监听亮屏、不常驻，用户那两个默认关闭的开关不受影响。
 * 前台通知与卡片本身共用同一个通知 id，用户看到的是一张卡片而不是两张。
 */
public class ChatMediaCardService extends Service {

    private static final String TAG = "ChatMediaCard";
    private static volatile ChatMediaCardService active;

    public static boolean isRunning() {
        return active != null;
    }

    public static void start(Context app, String action) {
        Intent i = new Intent(app, ChatMediaCardService.class).setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ContextCompat.startForegroundService(app, i);
            else app.startService(i);
        } catch (Throwable e) {
            DebugLog.d(TAG, "临时前台服务启动被拦 " + e);
            ChatMediaCard.get().onServiceStartFailed(e);
        }
    }

    public static void stop(Context app) {
        // 必须先把通知从前台服务上「摘下来」再停服务：直接 stopService 时系统会连前台通知一起撤掉，
        // 发完语音卡片就凭空消失了。DETACH 之后它就是一张普通通知，用户仍可划掉，状态也能继续刷新。
        ChatMediaCardService s = active;
        if (s != null) {
            try {
                s.detach();
            } catch (Throwable ignored) {
            }
        }
        if (app == null) return;
        try {
            app.stopService(new Intent(app, ChatMediaCardService.class));
        } catch (Throwable ignored) {
        }
    }

    /** 卡片刷新时把前台通知一起更新，避免录音期间状态卡在旧文案 */
    public static void updateForeground(Notification n) {
        ChatMediaCardService s = active;
        if (s == null || n == null) return;
        try {
            s.foreground(n);
        } catch (Throwable e) {
            DebugLog.d(TAG, "前台通知更新失败 " + e);
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        active = this;
        // startForegroundService 后必须尽快 startForeground（5 秒），否则系统直接杀服务
        try {
            foreground(ChatMediaCard.get().buildNotification());
        } catch (Throwable e) {
            DebugLog.d(TAG, "前台服务首帧通知失败 " + e);
            ChatMediaCard.get().onServiceStartFailed(e);
        }
    }

    private void foreground(Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(Notify.CHAT_MEDIA_CARD_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
        } else {
            startForeground(Notify.CHAT_MEDIA_CARD_ID, n);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        try {
            foreground(ChatMediaCard.get().buildNotification());
        } catch (Throwable e) {
            DebugLog.d(TAG, "前台服务启动受限 " + e);
            ChatMediaCard.get().onServiceStartFailed(e);
            detach();
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ChatMediaCard.ACTION_START_RECORD.equals(action)) {
            ChatMediaCard.get().beginRecord();
        } else if (ChatMediaCard.ACTION_STOP_SERVICE.equals(action)) {
            detach();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /** 把通知从服务上摘下来：服务停止后卡片仍留在通知栏，且变成用户可划掉的普通通知 */
    private void detach() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_DETACH);
            else stopForeground(false);
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onDestroy() {
        active = null;
        ChatMediaCard.get().onServiceGone();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
