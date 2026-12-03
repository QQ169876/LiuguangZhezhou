package com.fongmi.android.tv.chat;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * 锁屏媒体卡片的通知按钮 / 卡片点击 / 被划掉的入口（仅手机端在 AndroidManifest 注册）。
 * 用广播而不是直接 startActivity：通知 Action 点下去时 APP 常在后台，广播最稳，
 * 需要开界面（点卡片看消息）时再由 ChatMediaCard 自己决定，且带 try/catch 留日志。
 */
public class ChatMediaCardReceiver extends BroadcastReceiver {

    @Override
    public void onReceive(Context ctx, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        if (action == null) return;
        Context app = ctx == null ? null : ctx.getApplicationContext();
        ChatMediaCard.get().onAction(app, action);
    }
}
