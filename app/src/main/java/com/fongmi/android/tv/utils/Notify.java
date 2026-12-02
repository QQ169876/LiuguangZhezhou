package com.fongmi.android.tv.utils;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Build;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.app.NotificationChannelCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentActivity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.databinding.ViewProgressBinding;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

public class Notify {

    public static final String DEFAULT = "default";
    /** 换过 id：旧 "chat" 渠道声音创建后不可改，新版提示音由 ChatTone 自己播，渠道必须静音避免双响 */
    public static final String CHAT = "chat_v2";
    public static final int ID = 9527;
    public static final int CHAT_ID = 9528;
    private AlertDialog mDialog;
    private Toast mToast;

    private static class Loader {
        static volatile Notify INSTANCE = new Notify();
    }

    private static Notify get() {
        return Loader.INSTANCE;
    }

    public static void createChannel() {
        NotificationManagerCompat notifyMgr = NotificationManagerCompat.from(App.get());
        notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(DEFAULT, NotificationManagerCompat.IMPORTANCE_LOW).setName("TV").build());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) App.get().getSystemService(Context.NOTIFICATION_SERVICE);
            nm.deleteNotificationChannel("chat"); // 清掉旧渠道，避免设置里出现两个「交流」
            NotificationChannel ch = new NotificationChannel(CHAT, "交流消息",
                    Util.isMobile() ? NotificationManager.IMPORTANCE_HIGH : NotificationManager.IMPORTANCE_DEFAULT);
            ch.setSound(null, null);   // 提示音由 ChatTone 控制，渠道静音，避免与系统默认音双响
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        } else {
            notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("交流消息").build());
        }
    }

    /**
     * 消息通知（微信式）：同一条通知不断刷新，点击进交流页；手机端渠道为 IMPORTANCE_HIGH 会横幅弹出。
     * 声音统一交给 ChatTone（交流页前台不响、其余场景才响），所以这里显式静音，避免和渠道默认音双响。
     * content 只放摘要，不放附件。
     */
    public static void showChat(String title, String text) {
        if (!granted()) return;
        try {
            android.content.Intent open = new android.content.Intent(App.get(), com.fongmi.android.tv.chat.ChatActivity.class);
            // 与交流页图标 / 浮层同一套规则：把已有页面提到前台复用，不再叠一个旧列表出来
            open.addFlags(android.content.Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP);
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(App.get(), CHAT_ID,
                    open,
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(App.get(), CHAT)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setCategory(androidx.core.app.NotificationCompat.CATEGORY_MESSAGE)
                    .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
                    .setSound(null)
                    .setWhen(System.currentTimeMillis())
                    .setShowWhen(true)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            NotificationManagerCompat.from(App.get()).notify(CHAT_ID, b.build());
        } catch (Throwable ignored) {
        }
    }

    /**
     * 撤销通知栏里挂着的交流消息：和微信点进会话一样，打开交流页就算「已经看到了」。
     * 系统通知和提示音目的一致，都只在用户不在交流界面时用于提醒看新消息，
     * 人已经在交流页了，旧提醒就没有继续占着通知栏的必要。只清交流这一条，不动其它通知。
     */
    public static void cancelChat() {
        try {
            NotificationManagerCompat.from(App.get()).cancel(CHAT_ID);
        } catch (Throwable ignored) {
        }
    }

    /**
     * 「光光·温柔」提示音（马先生 2026-12-02 选定，音源 光光_A_温柔.m4a）：
     * 已解码为重采样后的 res/raw/chat_guangguang.wav（22050Hz / 单声道 / 16bit PCM，
     * 约 0.65 秒、峰值 41.8%FS，电平与旧音持平）。保留 WAV 格式是为了让 SoundPool
     * 在老盒子 / TV 上稳定可播，不引入系统 AAC 解码差异；原 m4a 只在制作时用，不进包。
     * 不依赖系统短信/通知提示音（盒子/电视上系统提示音常常是静音或没有）。
     * 用 SoundPool 自己播，而不是塞进通知渠道：渠道声音创建后不可改，且会和这里双响。
     * 响不响完全由 ChatClient.notifyGlobal 判断（交流页前台不调用 = 自动静音）。
     */
    private static class Tone {
        static final Tone INSTANCE = new Tone();
        final SoundPool pool;
        final int id;
        volatile boolean loaded;

        Tone() {
            SoundPool p = null;
            int sid = 0;
            try {
                p = new SoundPool.Builder().setMaxStreams(1)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                .build())
                        .build();
                p.setOnLoadCompleteListener((sp, sampleId, status) -> loaded = status == 0);
                sid = p.load(App.get(), R.raw.chat_guangguang, 1);
            } catch (Throwable t) {
                DebugLog.d("Notify", "提示音初始化失败 " + t);
            }
            pool = p;
            id = sid;
        }
    }

    public static void playChatTone() {
        try {
            Tone t = Tone.INSTANCE;
            if (t.pool != null && t.loaded) t.pool.play(t.id, 1f, 1f, 1, 0, 1f);
        } catch (Throwable ignored) {
        }
    }

    public static String getError(int resId, Throwable e) {
        if (TextUtils.isEmpty(e.getMessage())) return ResUtil.getString(resId);
        return ResUtil.getString(resId) + "\n" + e.getMessage();
    }

    /** 通知发不发得出去（安卓 13 起要单独授权）；发不出去的兜底得让调用方知道，好换别的路 */
    public static boolean granted() {
        return ContextCompat.checkSelfPermission(App.get(), Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    public static void show(Notification notification) {
        if (!granted()) return;
        NotificationManagerCompat.from(App.get()).notify(ID, notification);
    }

    public static void show(int resId) {
        if (resId != 0) show(ResUtil.getString(resId));
    }

    public static void show(String text) {
        if (!TextUtils.isEmpty(text)) get().makeText(text);
    }

    public static void progress(Context context) {
        dismiss();
        get().create(context);
    }

    /**
     * Fragment 版：异步回调、二级对话框的点击都常常落在 Fragment 已经分离之后，
     * 这时候 requireActivity() 自己就会抛异常把 App 带崩，所以这里先看还挂不挂得上。
     */
    public static void progress(Fragment fragment) {
        if (fragment == null || !fragment.isAdded()) return;
        FragmentActivity activity = fragment.getActivity();
        if (activity == null) return;
        progress(activity);
    }

    public static void dismiss() {
        try {
            if (get().mDialog != null) {
                DebugLog.d("Notify", "转圈框关闭");
                get().mDialog.dismiss();
                DebugLog.d("Notify", "转圈框已关");
            }
        } catch (Exception ignored) {
        }
    }

    /**
     * 转圈提示框：异步回调常常落在页面已经切走之后，
     * 这时候再 show 会抛 BadTokenException 直接崩，所以状态不对就不弹。
     */
    private void create(Context context) {
        if (!alive(context)) return;
        try {
            ViewProgressBinding binding = ViewProgressBinding.inflate(LayoutInflater.from(context));
            mDialog = new MaterialAlertDialogBuilder(context).setView(binding.getRoot()).create();
            if (mDialog.getWindow() != null) mDialog.getWindow().setBackgroundDrawableResource(android.R.color.transparent);
            mDialog.show();
        } catch (Exception ignored) {
            mDialog = null;
        }
    }

    private boolean alive(Context context) {
        if (context == null) return false;
        if (context instanceof android.app.Activity) {
            android.app.Activity activity = (android.app.Activity) context;
            if (activity.isFinishing() || activity.isDestroyed()) return false;
        }
        return true;
    }

    private void makeText(String text) {
        if (mToast != null) mToast.cancel();
        mToast = Toast.makeText(App.get(), text, Toast.LENGTH_LONG);
        DebugLog.d("Notify", "Toast 弹出 " + text);
        mToast.show();
        DebugLog.d("Notify", "Toast 已弹");
    }
}
