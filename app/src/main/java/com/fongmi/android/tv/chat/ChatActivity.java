package com.fongmi.android.tv.chat;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.ui.activity.SearchActivity;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** 交流页（手机/TV 共用，纯代码构建 UI）。 */
public class ChatActivity extends AppCompatActivity {

    private static final int REQ_FILE = 2001;

    public static void start(Activity activity) {
        activity.startActivity(new Intent(activity, ChatActivity.class));
    }

    private RecyclerView list;
    private ChatAdapter adapter;
    private TextView channelView;
    private EditText input;
    private String channel;
    private long before;
    private boolean loading;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EventBus.getDefault().register(this);
        channel = ChatConfig.channel();
        buildUI();
        if (!TextUtils.isEmpty(channel)) loadHistory();
        else chooseChannel();
    }

    @Override
    protected void onDestroy() {
        EventBus.getDefault().unregister(this);
        super.onDestroy();
    }

    private void buildUI() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(12);
        root.setPadding(pad, pad, pad, pad);
        setContentView(root);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        channelView = new TextView(this);
        channelView.setTextSize(16);
        channelView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        channelView.setText(TextUtils.isEmpty(channel) ? "未选择频道" : channel);
        channelView.setOnClickListener(v -> chooseChannel());
        top.addView(channelView);

        Button more = new Button(this);
        more.setText("更多");
        more.setOnClickListener(v -> {
            if (before > 0) ChatClient.get().pull(channel, before);
        });
        top.addView(more);

        Button manage = new Button(this);
        manage.setText("管理");
        manage.setOnClickListener(v -> manageChannels());
        top.addView(manage);
        root.addView(top);

        list = new RecyclerView(this);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new ChatAdapter(new ChatAdapter.OnCardClick() {
            @Override
            public void share(ChatMessage m) {
                onShareClick(m);
            }

            @Override
            public void file(ChatMessage m) {
                onFileClick(m);
            }
        });
        list.setAdapter(adapter);
        list.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(list);

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        input = new EditText(this);
        input.setHint("输入消息");
        input.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bottom.addView(input);

        Button voice = new Button(this);
        voice.setText("语音");
        voice.setOnClickListener(v -> pickFile(true));
        bottom.addView(voice);

        Button attach = new Button(this);
        attach.setText("附件");
        attach.setOnClickListener(v -> pickFile(false));
        bottom.addView(attach);

        Button send = new Button(this);
        send.setText("发送");
        send.setOnClickListener(v -> send());
        bottom.addView(send);
        root.addView(bottom);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    private void chooseChannel() {
        String[]chs = ChatConfig.channels();
        android.widget.EditText edit = new android.widget.EditText(this);
        edit.setHint("输入频道名（6位以上，数字/小写字母/中文）");
        new AlertDialog.Builder(this)
                .setTitle("加入频道")
                .setView(edit)
                .setPositiveButton("加入", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    if (!ChatCrypto.validChannel(name)) {
                        Toast.makeText(this, "频道名需 6 位以上，仅数字/小写字母/中文", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    channel = name;
                    ChatConfig.channel(name);
                    ChatClient.get().join(name);
                    channelView.setText(name);
                    loadHistory();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void manageChannels() {
        String[]chs = ChatConfig.channels();
        if (chs.length == 0) {
            chooseChannel();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("频道管理")
                .setItems(chs, (d, which) -> {
                    String name = chs[which];
                    new AlertDialog.Builder(this)
                            .setTitle("退出频道：" + name)
                            .setMessage("退出后不再接收该频道消息。服务端暂存期内重新加入仍可看到旧消息。")
                            .setPositiveButton("仅退出", (dd, ww) -> quit(name, false))
                            .setNeutralButton("退出并删除本地记录", (dd, ww) -> quit(name, true))
                            .setNegativeButton("取消", null)
                            .show();
                })
                .setNeutralButton("添加频道", (d, w) -> chooseChannel())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void quit(String name, boolean delete) {
        ChatClient.get().leave(name);
        if (delete) ChatDatabase.get().dao().clear(ChatCrypto.room(name));
        if (name.equals(channel)) {
            channel = "";
            channelView.setText("未选择频道");
            adapter.set(new ArrayList<ChatMessage>());
        }
    }

    private void loadHistory() {
        if (TextUtils.isEmpty(channel) || loading) return;
        loading = true;
        before = 0;
        ChatClient.get().pull(channel, 0);
    }

    private void send() {
        String text = input.getText().toString();
        if (TextUtils.isEmpty(text)) return;
        if (TextUtils.isEmpty(channel)) {
            Toast.makeText(this, "请先加入频道", Toast.LENGTH_SHORT).show();
            return;
        }
        ChatManager.get().sendText(channel, text);
        input.setText("");
    }

    private void pickFile(boolean voice) {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        if (voice) i.setType("audio/*");
        startActivityForResult(i, voice ? REQ_FILE + 1 : REQ_FILE);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        boolean voice = req == REQ_FILE + 1;
        boolean ok = voice ? ChatManager.get().sendVoice(channel, uri) : ChatManager.get().sendFile(channel, uri, "file", null);
        Toast.makeText(this, ok ? "已发送" : "发送失败（可能超过限额）", Toast.LENGTH_SHORT).show();
    }

    private void onShareClick(ChatMessage m) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(m.getPlain());
            String title = j.optString("title");
            if (!TextUtils.isEmpty(title)) SearchActivity.start(this, title);
        } catch (Exception ignored) {
        }
    }

    private void onFileClick(ChatMessage m) {
        if (TextUtils.isEmpty(m.fileId)) return;
        File f = ChatLimits.file(m.fileId);
        if (!f.exists()) {
            Toast.makeText(this, "附件未下载，请稍候", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                boolean ok = ChatClient.get().download(m.channel, m.fileId, f);
                runOnUiThread(() -> Toast.makeText(this, ok ? "已下载，请再次点击" : "下载失败", Toast.LENGTH_SHORT).show());
            }).start();
            return;
        }
        if (System.currentTimeMillis() - f.lastModified() > 7L * 24 * 60 * 60 * 1000) {
            Toast.makeText(this, "附件已过期清理", Toast.LENGTH_SHORT).show();
            f.delete();
            return;
        }
        try {
            java.io.ByteArrayOutputStream bos2 = new java.io.ByteArrayOutputStream();
            java.io.FileInputStream fis = new java.io.FileInputStream(f);
            byte[] buf2 = new byte[8192];
            int k;
            while ((k = fis.read(buf2)) != -1) bos2.write(buf2, 0, k);
            fis.close();
            byte[] plain = ChatCrypto.decryptBytes(m.channel, bos2.toByteArray());
            File out = new File(getExternalFilesDir(null), m.fileName);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
            fos.write(plain);
            fos.close();
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(androidx.core.content.FileProvider.getUriForFile(this, getPackageName() + ".provider", out), mimeOf(m.fileName));
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "打开失败", Toast.LENGTH_SHORT).show();
        }
    }

    private String mimeOf(String name) {
        if (name.endsWith(".apk")) return "application/vnd.android.package-archive";
        if (name.endsWith(".mp4")) return "video/mp4";
        if (name.endsWith(".mp3") || name.endsWith(".m4a")) return "audio/*";
        return "*/*";
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onChat(ChatEvent e) {
        if (e.getType() == ChatEvent.Type.HISTORY) {
            loading = false;
            List<ChatMessage> items = e.getItems();
            if (items != null && !items.isEmpty()) {
                if (before == 0) adapter.set(items);
                else adapter.addTop(items);
                long min = Long.MAX_VALUE;
                for (ChatMessage m : items) min = Math.min(min, m.seq);
                before = min;
            }
        } else if (e.getType() == ChatEvent.Type.MESSAGE) {
            ChatMessage m = e.getMessage();
            if (m != null && m.channel.equals(channel)) adapter.add(m);
        }
    }
}
