package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.fongmi.android.tv.App;

import java.lang.ref.WeakReference;

/**
 * 应用内新消息浮层：由 App 在所有页面统一 attach，任何界面收到消息都能立刻看到，
 * 像微信横幅一样几秒后自动收起；点击直接进交流页。交流页自己会实时追加列表，不打扰。
 */
public class ChatOverlay {

    private static volatile ChatOverlay instance;
    private WeakReference<Activity> host;
    private TextView view;
    private int count;

    private final Runnable hide = () -> {
        try {
            if (view != null) view.setVisibility(View.GONE);
            count = 0;
        } catch (Throwable ignored) {
        }
    };

    public static ChatOverlay get() {
        if (instance == null) instance = new ChatOverlay();
        return instance;
    }

    /** 任意页面 onResume 时调用；切换页面会重建浮层，避免挂在已销毁的窗口上 */
    public void attach(Activity activity) {
        if (!LowSpec.chat()) return;
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (host != null && host.get() == activity && view != null && view.getParent() != null) return;
        detach();
        host = new WeakReference<>(activity);
        if (!ChatConfig.overlayOnPlay()) return;
        try {
            ViewGroup root = activity.findViewById(android.R.id.content);
            if (root == null) return;
            view = new TextView(activity);
            view.setTextSize(13);
            view.setTextColor(0xFFFFFFFF);
            view.setBackgroundColor(0xCC202020);
            int p = (int) (8 * activity.getResources().getDisplayMetrics().density);
            view.setPadding(p, p / 2, p, p / 2);
            ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            root.addView(view, lp);
            view.setX(p);
            view.setY(p);
            view.setClickable(true);
            view.setOnClickListener(v -> {
                Activity cur = host.get();
                if (cur != null) ChatActivity.start(cur);
            });
            view.setVisibility(View.GONE);
        } catch (Throwable ignored) {
        }
    }

    public void detach() {
        try {
            if (view != null && view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        } catch (Throwable ignored) {
        }
        App.removeCallbacks(hide);
        view = null;
        count = 0;
        host = null;
    }

    /** 收到消息时调用（可从任意线程）；交流页前台时不弹，5 秒自动收起 */
    public void show(String text) {
        if (!LowSpec.chat()) return;
        if (!ChatConfig.overlayOnPlay()) return;
        final String body = text == null ? "" : text.length() > 40 ? text.substring(0, 40) : text;
        App.post(() -> {
            try {
                Activity top = App.activity();
                // 与提示音 / 系统通知共用前台计数：交流页或交流设置页在前台时不弹浮层
                if (ChatActivity.isChatPageShowing()
                        || top instanceof ChatActivity
                        || top instanceof com.fongmi.android.tv.chat.ChatSettingActivity) return;
                if (view == null || view.getParent() == null) {
                    if (top != null) attach(top);
                }
                if (view == null) return;
                count++;
                view.setText("交流 · 新消息 " + count + " 条\n" + body);
                view.bringToFront();
                view.setVisibility(View.VISIBLE);
                App.post(hide, 5000);
            } catch (Throwable ignored) {
            }
        });
    }
}
