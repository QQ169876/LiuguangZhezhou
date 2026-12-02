package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayList;
import java.util.List;

/**
 * 交流设置：与「播放设置」平行的独立页面，手机 / TV 两端共用这一套 UI 与逻辑。
 * APP 整体设置里的「交流设置」和交流窗口右上角的「设置」都指向这里，避免两处各写一份。
 */
public class ChatSettingActivity extends AppCompatActivity {

    public static void start(Activity activity) {
        if (!LowSpec.chat()) { LowSpec.block(activity); return; }
        activity.startActivity(new Intent(activity, ChatSettingActivity.class));
    }

    private EditText nickEdit;
    private EditText serverEdit;
    private TextView channelView;
    private CheckBox overlayBox;
    private CheckBox notifyBox;
    private CheckBox toneBox;
    private Button tonePickBtn;
    private String pendingTone;
    private CheckBox muteFullBox;
    private CheckBox autoVoiceBox;
    private CheckBox noVoiceFullBox;
    private TextView voiceHint;
    private CheckBox badgeBox;
    private final List<View> focusables = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!LowSpec.chat()) { finish(); return; }
        setContentView(buildUI());
    }

    @Override
    protected void onStart() {
        super.onStart();
        // 设置页也算「交流界面在前台」：与聊天页共用计数，切换时不会出现静默空档
        ChatActivity.enterChatPage();
    }

    @Override
    protected void onStop() {
        ChatActivity.leaveChatPage();
        super.onStop();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 进交流设置同样撤掉通知栏里的交流提醒，和打开聊天页保持一致
        com.fongmi.android.tv.utils.Notify.cancelChat();
    }

    private View buildUI() {
        boolean tv = Util.isLeanback();
        int pad = dp(tv ? 24 : 16);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = new TextView(this);
        title.setText("交流设置");
        title.setTextColor(Color.WHITE);
        title.setTextSize(tv ? 24 : 20);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(-2, -2);
        titleLp.bottomMargin = dp(6);
        root.addView(title, titleLp);

        TextView tip = new TextView(this);
        tip.setText("服务器、昵称、频道、消息通知、提示音及其音源选择、自动播放语音及其全屏观影例外都集中在此设置。对话记录与附件仅存本机，不参与局域网 / WebDAV 同步。");
        tip.setTextColor(0xFFAAAAAA);
        tip.setTextSize(tv ? 15 : 13);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(-2, -2);
        tipLp.bottomMargin = dp(18);
        root.addView(tip, tipLp);

        addSection(root, "服务器设置");
        serverEdit = addField(root, "交流服务器", ChatConfig.server(), "如 43.165.3.81:50007");

        addSection(root, "昵称设置");
        nickEdit = addField(root, "昵称", ChatConfig.nick(), "用于消息显示的昵称");

        addSection(root, "频道设置");
        channelView = new TextView(this);
        channelView.setText(TextUtils.isEmpty(ChatConfig.channel()) ? "未选择频道" : ChatConfig.channel());
        channelView.setTextColor(0xFFDDDDDD);
        channelView.setTextSize(tv ? 18 : 15);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(-2, -2);
        chLp.bottomMargin = dp(8);
        root.addView(channelView, chLp);
        addButton(root, "切换 / 添加频道", v -> chooseChannel());
        addButton(root, "频道管理（退出频道）", v -> manageChannels());

        addSection(root, "消息通知设置");
        notifyBox = addCheck(root, "新消息通知（交流页外弹出系统通知）", ChatConfig.notifyOnPlay());
        toneBox = addCheck(root, "新消息提示音（交流页打开时自动静音）", ChatConfig.msgTone());
        // 音源选择：默认仍是已上线的「光光·温柔」，猫叫只作备选，升级后行为不突变
        pendingTone = ChatConfig.tone();
        tonePickBtn = addButton(root, toneLabel(), v -> chooseTone());
        addButton(root, "试听当前提示音", v -> com.fongmi.android.tv.utils.Notify.playChatTone(pendingTone));
        addHint(root, "两种提示音都是 APP 内置短音，不依赖系统提示音，也不读外部文件：默认「光光·温柔」，备选「奶声猫叫」（0.38 秒）。选中后可直接试听，保存后生效；此选择参与局域网 / WebDAV 同步。关掉上面的「新消息提示音」总开关则任何音都不响。");
        muteFullBox = addCheck(root, "全屏播放时新消息静音", ChatConfig.muteFullscreen());
        overlayBox = addCheck(root, "播放时显示交流浮层", ChatConfig.overlayOnPlay());
        addHint(root, "与微信一致：交流界面在前台时不弹通知、不响铃；交流页在后台或未打开时才提醒。「全屏播放时新消息静音」只静提示音，不管通知横幅 / 浮层 / 未读角标，也不决定语音消息要不要自动播放（那由下面「自动播放语音消息」单独控制），两者互不影响。");

        addSection(root, "自动播放语音设置");
        autoVoiceBox = addCheck(root, "自动播放语音消息（任何状态下）", ChatConfig.autoPlayVoice());
        noVoiceFullBox = addCheck(root, "全屏观影时不自动播放语音消息", ChatConfig.noAutoVoiceFullscreen());
        voiceHint = addHint(root, "");
        // 两级开关不是并列关系：总开关关时例外项无意义，置灰并明确说明，避免用户以为勾了就生效
        autoVoiceBox.setOnCheckedChangeListener((button, checked) -> updateVoiceHint());

        addSection(root, "未读提醒");
        badgeBox = addCheck(root, "首页交流图标显示未读提醒", ChatConfig.badgeEnabled());

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(-1, -2);
        actLp.topMargin = dp(20);
        root.addView(actions, actLp);

        Button save = new Button(this);
        save.setText("保存");
        save.setOnClickListener(v -> save());
        actions.addView(save, new LinearLayout.LayoutParams(-2, -2, 1));

        Button cancel = new Button(this);
        cancel.setText("返回");
        cancel.setOnClickListener(v -> finish());
        actions.addView(cancel, new LinearLayout.LayoutParams(-2, -2, 1));

        if (tv) setupTvFocus(save, cancel);
        if (!tv) applyInsets(root, pad);
        updateVoiceHint(); // 放在焦点链建好之后，让置灰项同时退出 TV 遥控器焦点
        return scroll;
    }

    private void addSection(LinearLayout root, String text) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(0xFF7FB2FF);
        v.setTextSize(Util.isLeanback() ? 17 : 14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(20);
        lp.bottomMargin = dp(8);
        root.addView(v, lp);
    }

    private EditText addField(LinearLayout root, String label, String value, String hint) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFCCCCCC);
        tv.setTextSize(Util.isLeanback() ? 16 : 13);
        root.addView(tv, new LinearLayout.LayoutParams(-2, -2));
        EditText edit = new EditText(this);
        edit.setText(value == null ? "" : value);
        edit.setHint(hint);
        edit.setSingleLine(true);
        edit.setTextColor(Color.WHITE);
        edit.setHintTextColor(0xFF777777);
        edit.setId(View.generateViewId());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        root.addView(edit, lp);
        focusables.add(edit);
        return edit;
    }

    private Button addButton(LinearLayout root, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setId(View.generateViewId());
        b.setOnClickListener(l);
        root.addView(b, new LinearLayout.LayoutParams(-1, -2));
        focusables.add(b);
        return b;
    }

    /** 开关下方的小字说明，不进 TV 焦点链 */
    private TextView addHint(LinearLayout root, String text) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(0xFF888888);
        v.setTextSize(Util.isLeanback() ? 14 : 12);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(8);
        root.addView(v, lp);
        return v;
    }

    /** 两级语音开关的联动说明：总闸优先于例外，总闸关时例外项置灰但保留用户勾选 */
    private void updateVoiceHint() {
        boolean on = autoVoiceBox.isChecked();
        noVoiceFullBox.setEnabled(on);
        noVoiceFullBox.setAlpha(on ? 1f : 0.45f);
        // TV 遥控器：置灰项不该还占一个焦点位置（按上去没反应会像卡住）。
        // 每次联动都按「当前可聚焦的项」重新串一遍上下链，禁用时跳过、重新启用时自动挂回来。
        noVoiceFullBox.setFocusable(on);
        noVoiceFullBox.setFocusableInTouchMode(on); // 触摸模式下也一并摘掉，避免 isFocusable 判定残留
        if (Util.isLeanback()) rebuildTvFocus();
        voiceHint.setText(on
                ? "总开关已打开：任何状态下收到新语音都会自动播放（交流页内、首页、后台、非全屏播放页都算）。下面这项是唯一例外——勾上后，只有全屏观影时不自动播，避免语音盖住影片声音；不勾就是字面意义的「任何状态都播」。手动点开语音消息始终可播。"
                : "总开关已关闭：任何状态都不会自动播放语音消息，下面这项暂不生效（会保留您的勾选，打开总开关后恢复）。手动点开语音消息始终可播。");
    }

    /** 焦点链只串「当前可聚焦」的项；置灰的例外开关从链里摘掉，重新启用后自动回到原位置 */
    private void rebuildTvFocus() {
        List<View> chain = new ArrayList<>();
        for (View v : focusables) if (v.isFocusable()) chain.add(v);
        for (int i = 0; i < chain.size(); i++) {
            View v = chain.get(i);
            v.setNextFocusUpId(i > 0 ? chain.get(i - 1).getId() : v.getId());
            v.setNextFocusDownId(i < chain.size() - 1 ? chain.get(i + 1).getId() : v.getId());
        }
    }

    private CheckBox addCheck(LinearLayout root, String text, boolean checked) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setChecked(checked);
        c.setTextColor(0xFFDDDDDD);
        c.setTextSize(Util.isLeanback() ? 17 : 14);
        c.setId(View.generateViewId());
        root.addView(c, new LinearLayout.LayoutParams(-1, -2));
        focusables.add(c);
        return c;
    }

    /** TV 遥控器：把全部输入项与按钮串成一条上下焦点链 */
    private void setupTvFocus(Button save, Button cancel) {
        save.setId(View.generateViewId());
        cancel.setId(View.generateViewId());
        focusables.add(save);
        focusables.add(cancel);
        for (View v : focusables) {
            v.setFocusable(true);
            v.setFocusableInTouchMode(true);
            v.setBackgroundResource(R.drawable.selector_chat_focus);
        }
        for (int i = 0; i < focusables.size(); i++) {
            View v = focusables.get(i);
            if (i > 0) v.setNextFocusUpId(focusables.get(i - 1).getId());
            if (i < focusables.size() - 1) v.setNextFocusDownId(focusables.get(i + 1).getId());
        }
        focusables.get(0).post(() -> focusables.get(0).requestFocus());
    }

    /** 手机端 edge-to-edge：避开状态栏与导航栏 / 输入法 */
    private void applyInsets(View root, int pad) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsetsCompat.Type.ime() | WindowInsetsCompat.Type.navigationBars()).bottom;
            v.setPadding(pad, pad + top, pad, pad + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    private void save() {
        String n = nickEdit.getText().toString().trim();
        if (!n.isEmpty()) ChatConfig.nick(n);
        String s = serverEdit.getText().toString().trim();
        if (!s.isEmpty()) ChatConfig.server(s);
        ChatConfig.overlayOnPlay(overlayBox.isChecked());
        ChatConfig.notifyOnPlay(notifyBox.isChecked());
        ChatConfig.autoPlayVoice(autoVoiceBox.isChecked());
        ChatConfig.noAutoVoiceFullscreen(noVoiceFullBox.isChecked());
        ChatConfig.msgTone(toneBox.isChecked());
        ChatConfig.tone(pendingTone);
        ChatConfig.muteFullscreen(muteFullBox.isChecked());
        ChatConfig.badgeEnabled(badgeBox.isChecked());
        ChatClient.get().restart();
        ChatEvent.unread();
        Toast.makeText(this, "已保存", Toast.LENGTH_SHORT).show();
        finish();
    }

    private String toneLabel() {
        return "提示音：" + (ChatConfig.TONE_MEOW.equals(pendingTone) ? "奶声猫叫" : "光光·温柔") + "（点击切换）";
    }

    /** 提示音音源单选：选中即试听，保存才落地；返回不保存时不会改动现有设置 */
    private void chooseTone() {
        String[] labels = {"光光·温柔（默认）", "奶声猫叫（备选）"};
        String[] values = {ChatConfig.TONE_GUANGGUANG, ChatConfig.TONE_MEOW};
        int current = ChatConfig.TONE_MEOW.equals(pendingTone) ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("新消息提示音")
                .setSingleChoiceItems(labels, current, (d, which) -> {
                    pendingTone = values[which];
                    tonePickBtn.setText(toneLabel());
                    com.fongmi.android.tv.utils.Notify.playChatTone(pendingTone);
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseChannel() {
        EditText edit = new EditText(this);
        edit.setHint("频道名需 6 位以上，仅数字/小写字母/中文");
        edit.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("切换 / 添加频道")
                .setView(edit)
                .setPositiveButton("确定", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    if (!ChatCrypto.validChannel(name)) {
                        Toast.makeText(this, "频道名需 6 位以上，仅数字/小写字母/中文", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ChatConfig.channel(name);
                    ChatClient.get().checkSettings();
                    ChatClient.get().join(name);
                    channelView.setText(name);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void manageChannels() {
        String[] chs = ChatConfig.channels();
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
                .setNeutralButton("切换 / 添加频道", (d, w) -> chooseChannel())
                .setNegativeButton("关闭", null)
                .show();
    }

    private void quit(String name, boolean delete) {
        // leave() 内部 removeChannel 会在退出当前频道时顺手清空 chat_channel，
        // 所以要先把退出前的当前频道存下来，否则下面用 ChatConfig.channel() 判断永远不成立、显示不更新。
        String current = ChatConfig.channel();
        ChatClient.get().leave(name);
        if (delete) ChatDatabase.get().dao().clear(ChatCrypto.room(name));
        ChatConfig.removeChannel(name);
        if (name.equals(current)) channelView.setText("未选择频道");
        ChatClient.get().checkSettings();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
