package com.fongmi.android.tv.chat;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.ui.activity.SearchActivity;
import com.fongmi.android.tv.utils.Util;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** 交流页（手机/TV 共用，纯代码构建 UI）。 */
public class ChatActivity extends AppCompatActivity {

    private static final int REQ_FILE = 2001;
    private static final int REQ_RECORD = 2002;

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
    private Button voiceBtn;
    private Button switchBtn;
    private Button sendBtn;
    private LinearLayoutManager layoutManager;
    private boolean voiceMode;
    private final ChatRecorder recorder = new ChatRecorder();
    private boolean cancelRecord;
    private float downY;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        EventBus.getDefault().register(this);
        recorder.setListener(() -> runOnUiThread(() -> finishRecord(false)));
        channel = ChatConfig.channel();
        buildUI();
        if (!TextUtils.isEmpty(channel)) loadHistory();
        else chooseChannel();
    }

    @Override
    protected void onDestroy() {
        EventBus.getDefault().unregister(this);
        recorder.cancel();
        super.onDestroy();
    }

    private void buildUI() {
        boolean tv = Util.isLeanback();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(tv ? 24 : 12);
        root.setPadding(pad, pad, pad, pad);
        setContentView(root);

        // 手机端透明状态栏：顶栏「更多/管理」会被状态栏盖住，按系统栏 inset 把整体内容下移
        if (!tv) applyInsets(root, pad);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        channelView = new TextView(this);
        channelView.setId(View.generateViewId());
        channelView.setTextSize(tv ? 20 : 16);
        channelView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        channelView.setText(TextUtils.isEmpty(channel) ? "未选择频道" : channel);
        channelView.setOnClickListener(v -> chooseChannel());
        top.addView(channelView);

        Button more = new Button(this);
        more.setId(View.generateViewId());
        more.setText("更多");
        more.setOnClickListener(v -> {
            if (before > 0) ChatClient.get().pull(channel, before);
        });
        top.addView(more);

        Button manage = new Button(this);
        manage.setId(View.generateViewId());
        manage.setText("管理");
        manage.setOnClickListener(v -> manageChannels());
        top.addView(manage);
        root.addView(top);

        list = new RecyclerView(this);
        list.setId(View.generateViewId());
        layoutManager = new LinearLayoutManager(this);
        layoutManager.setStackFromEnd(true); // 最新消息贴底，方向与微信/QQ 一致
        list.setLayoutManager(layoutManager);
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
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        // 手机端底栏留白：发送键不贴屏幕右缘，留出点击热区
        if (!tv) bottom.setPadding(0, dp(6), dp(6), dp(6));

        if (!tv) {
            // 仿微信：左侧切换键在「文字输入」与「按住说话」之间切换
            switchBtn = new Button(this);
            switchBtn.setId(View.generateViewId());
            switchBtn.setText("语音");
            switchBtn.setMinWidth(dp(52));
            switchBtn.setOnClickListener(v -> toggleVoiceMode());
            bottom.addView(switchBtn);
        }

        input = new EditText(this);
        input.setId(View.generateViewId());
        input.setHint("输入消息");
        input.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        bottom.addView(input);

        if (!tv) {
            // 语音模式下占满输入区的「按住说话」大按钮，默认（文字模式）隐藏
            voiceBtn = new Button(this);
            voiceBtn.setId(View.generateViewId());
            voiceBtn.setText("按住说话");
            voiceBtn.setOnTouchListener(this::onVoiceTouch);
            voiceBtn.setVisibility(View.GONE);
            voiceBtn.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            bottom.addView(voiceBtn);
        }

        Button attach = new Button(this);
        attach.setId(View.generateViewId());
        attach.setText("附件");
        attach.setMinWidth(dp(52));
        attach.setOnClickListener(v -> pickFile(false));
        bottom.addView(attach);

        sendBtn = new Button(this);
        sendBtn.setId(View.generateViewId());
        sendBtn.setText("发送");
        sendBtn.setMinWidth(dp(60));
        sendBtn.setOnClickListener(v -> send());
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.setMargins(dp(4), 0, 0, 0);
        sendBtn.setLayoutParams(sendLp);
        bottom.addView(sendBtn);
        root.addView(bottom);

        if (tv) setupTvFocus(channelView, more, manage, list, input, attach, sendBtn);
    }

    /** 手机端让开透明状态栏/导航栏：顶栏按钮不再被状态栏遮挡 */
    private void applyInsets(View root, int pad) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            v.setPadding(pad, pad + top, pad, pad + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /** 仿微信切换：文字输入框 ↔ 按住说话（发送键只在文字模式出现） */
    private void toggleVoiceMode() {
        if (voiceBtn == null || switchBtn == null || recorder.isRecording()) return;
        voiceMode = !voiceMode;
        input.setVisibility(voiceMode ? View.GONE : View.VISIBLE);
        voiceBtn.setVisibility(voiceMode ? View.VISIBLE : View.GONE);
        sendBtn.setVisibility(voiceMode ? View.GONE : View.VISIBLE);
        switchBtn.setText(voiceMode ? "键盘" : "语音");
    }

    /** TV 遥控器：焦点高亮 + 明确的上下左右焦点链，进入页面默认聚焦消息列表（TV 无语音按钮） */
    private void setupTvFocus(TextView channel, Button more, Button manage, RecyclerView recycler, EditText edit, Button attach, Button send) {
        TextView[] items = {channel, more, manage, edit, attach, send};
        for (TextView v : items) {
            v.setFocusable(true);
            v.setFocusableInTouchMode(true);
            v.setBackgroundResource(R.drawable.selector_chat_focus);
            if (v != edit) v.setTextSize(18);
        }
        // 顶栏横向
        channel.setNextFocusRightId(more.getId());
        more.setNextFocusLeftId(channel.getId());
        more.setNextFocusRightId(manage.getId());
        manage.setNextFocusLeftId(more.getId());
        manage.setNextFocusDownId(recycler.getId());
        // 底栏横向（TV 无语音：输入框 → 附件 → 发送）
        edit.setNextFocusRightId(attach.getId());
        attach.setNextFocusLeftId(edit.getId());
        attach.setNextFocusRightId(send.getId());
        send.setNextFocusLeftId(attach.getId());
        // 消息列表与上下栏互通
        recycler.setFocusable(true);
        recycler.setNextFocusUpId(manage.getId());
        recycler.setNextFocusDownId(edit.getId());
        edit.setNextFocusUpId(recycler.getId());
        attach.setNextFocusUpId(recycler.getId());
        send.setNextFocusUpId(recycler.getId());
        // 默认焦点落在消息列表，遥控器上下即可翻看消息
        recycler.post(recycler::requestFocus);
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

    // ---------- 按住说话 ----------

    private boolean onVoiceTouch(View v, MotionEvent event) {
        if (TextUtils.isEmpty(channel)) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) Toast.makeText(this, "请先加入频道", Toast.LENGTH_SHORT).show();
            return true;
        }
        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                downY = event.getY();
                cancelRecord = false;
                startRecord();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (recorder.isRecording() && downY - event.getY() > dp(60)) cancelRecord = true;
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (recorder.isRecording()) finishRecord(cancelRecord || event.getAction() == MotionEvent.ACTION_CANCEL);
                return true;
            default:
                return true;
        }
    }

    private void startRecord() {
        if (!hasRecordPermission()) {
            requestRecord();
            return;
        }
        if (recorder.start(this)) {
            if (voiceBtn != null) voiceBtn.setText("松开发送 · 上滑取消");
        } else {
            Toast.makeText(this, "无法启动录音", Toast.LENGTH_SHORT).show();
        }
    }

    private void finishRecord(boolean cancel) {
        if (!recorder.isRecording()) return;
        File file = recorder.getOutput();
        int seconds = recorder.stop();
        resetVoiceBtn();
        if (cancel || seconds <= 0) {
            if (file != null && file.exists()) file.delete();
            if (cancel) Toast.makeText(this, "已取消", Toast.LENGTH_SHORT).show();
            return;
        }
        boolean ok = ChatManager.get().sendVoiceFile(channel, file, seconds);
        Toast.makeText(this, ok ? "已发送语音 " + seconds + " 秒" : "发送失败（可能超过限额）", Toast.LENGTH_SHORT).show();
    }

    private void resetVoiceBtn() {
        if (voiceBtn != null) voiceBtn.setText("按住说话");
    }

    private boolean hasRecordPermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRecord() {
        ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(req, permissions, grantResults);
        if (req == REQ_RECORD) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "已获得录音权限，请再按住说话", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "需要录音权限才能发语音", Toast.LENGTH_SHORT).show();
            }
        }
    }

    /** 语音消息点击播放：委托给全局播放器（下载/解密/播放逻辑与自动播放共用一份） */
    private void playVoice(ChatMessage m) {
        ChatVoicePlayer.get().play(m);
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
        if ("voice".equals(m.kind)) {
            playVoice(m);
            return;
        }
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
                // 服务端按 seq 降序（新→旧）返回；交流列表统一转成升序（旧→新），
                // 最新消息在底部 —— 与微信/QQ 方向一致，配合 setStackFromEnd 贴底。
                List<ChatMessage> asc = new ArrayList<>(items);
                Collections.reverse(asc);
                if (before == 0) {
                    adapter.set(asc);
                    scrollToBottom();
                } else {
                    adapter.addTop(asc); // 更早的一批插到顶部，保持当前位置
                }
                long min = Long.MAX_VALUE;
                for (ChatMessage m : asc) min = Math.min(min, m.seq);
                before = min;
            }
        } else if (e.getType() == ChatEvent.Type.MESSAGE) {
            ChatMessage m = e.getMessage();
            if (m != null && m.channel.equals(channel)) {
                adapter.add(m);
                scrollToBottom();
            }
        }
    }

    private void scrollToBottom() {
        int n = adapter.getItemCount();
        if (n > 0) list.scrollToPosition(n - 1);
    }
}
