package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

/** 交流设置：服务器地址 + 播放时浮层/通知开关。两端基础设置页共用。 */
public class ChatSettingDialog {

    public static void show(Activity activity) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = (int) (16 * activity.getResources().getDisplayMetrics().density);
        root.setPadding(p, p, p, p);

        EditText nick = new EditText(activity);
        nick.setHint("昵称");
        nick.setText(ChatConfig.nick());
        root.addView(nick);

        EditText server = new EditText(activity);
        server.setHint("交流服务器，如 43.165.3.81:50007");
        server.setText(ChatConfig.server());
        root.addView(server);

        CheckBox overlay = new CheckBox(activity);
        overlay.setText("播放时显示交流浮层");
        overlay.setChecked(ChatConfig.overlayOnPlay());
        root.addView(overlay);

        CheckBox notify = new CheckBox(activity);
        notify.setText("播放时显示消息通知");
        notify.setChecked(ChatConfig.notifyOnPlay());
        root.addView(notify);

        CheckBox autoVoice = new CheckBox(activity);
        autoVoice.setText("自动播放语音（收到新语音时自动播放）");
        autoVoice.setChecked(ChatConfig.autoPlayVoice());
        root.addView(autoVoice);

        new AlertDialog.Builder(activity)
                .setTitle("交流设置")
                .setView(root)
                .setPositiveButton("保存", (d, w) -> {
                    String n = nick.getText().toString().trim();
                    if (!n.isEmpty()) ChatConfig.nick(n);
                    String s = server.getText().toString().trim();
                    if (!s.isEmpty()) ChatConfig.server(s);
                    ChatConfig.overlayOnPlay(overlay.isChecked());
                    ChatConfig.notifyOnPlay(notify.isChecked());
                    ChatConfig.autoPlayVoice(autoVoice.isChecked());
                    Toast.makeText(activity, "已保存", Toast.LENGTH_SHORT).show();
                    ChatClient.get().restart();
                })
                .setNegativeButton("取消", null)
                .show();
    }
}
