package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;

/** 播放时应用内交流浮层：轻量提示，不抢焦点，点击进聊天页。 */
public class ChatOverlay {

    private static volatile ChatOverlay instance;
    private WeakReference<Activity> host;
    private TextView view;
    private int count;

    public static ChatOverlay get() {
        if (instance == null) instance = new ChatOverlay();
        return instance;
    }

    /** 播放页 onStart 调用 */
    public void attach(Activity activity) {
        host = new WeakReference<>(activity);
        if (!ChatConfig.overlayOnPlay()) return;
        if (view != null && view.getParent() != null) return;
        try {
            Activity a = host.get();
            if (a == null) return;
            ViewGroup root = a.findViewById(android.R.id.content);
            if (root == null) return;
            view = new TextView(a);
            view.setTextSize(13);
            view.setTextColor(0xFFFFFFFF);
            view.setBackgroundColor(0xCC202020);
            int p = (int) (8 * a.getResources().getDisplayMetrics().density);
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

    /** 播放页 onStop 调用 */
    public void detach() {
        try {
            if (view != null && view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        } catch (Throwable ignored) {
        }
        view = null;
        count = 0;
        host = null;
    }

    /** 收到消息时调用 */
    public void show(String text) {
        if (view == null || !ChatConfig.overlayOnPlay()) return;
        count++;
        final String msg = "交流 · 新消息 " + count + " 条\n" + (text == null ? "" : text.length() > 40 ? text.substring(0, 40) : text);
        if (view.getHandler() != null) {
            view.post(() -> {
                try {
                    view.setText(msg);
                    view.setVisibility(View.VISIBLE);
                } catch (Throwable ignored) {
                }
            });
        }
    }
}
