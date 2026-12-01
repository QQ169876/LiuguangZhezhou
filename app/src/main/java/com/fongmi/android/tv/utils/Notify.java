package com.fongmi.android.tv.utils;

import android.Manifest;
import android.app.Notification;
import android.content.Context;
import android.content.pm.PackageManager;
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
    public static final String CHAT = "chat";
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
        notifyMgr.createNotificationChannel(new NotificationChannelCompat.Builder(CHAT, NotificationManagerCompat.IMPORTANCE_DEFAULT).setName("交流").build());
    }

    /** 消息通知：点击进聊天页；content 只放摘要，不放附件 */
    public static void showChat(String title, String text) {
        if (!granted()) return;
        try {
            android.app.PendingIntent pi = android.app.PendingIntent.getActivity(App.get(), CHAT_ID,
                    new android.content.Intent(App.get(), com.fongmi.android.tv.chat.ChatActivity.class),
                    android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_IMMUTABLE);
            androidx.core.app.NotificationCompat.Builder b = new androidx.core.app.NotificationCompat.Builder(App.get(), CHAT)
                    .setSmallIcon(R.drawable.ic_notification)
                    .setContentTitle(title)
                    .setContentText(text)
                    .setAutoCancel(true)
                    .setContentIntent(pi);
            NotificationManagerCompat.from(App.get()).notify(CHAT_ID, b.build());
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
