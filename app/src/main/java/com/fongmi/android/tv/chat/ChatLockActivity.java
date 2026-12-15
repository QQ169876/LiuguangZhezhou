package com.fongmi.android.tv.chat;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.GestureDetector;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.setting.LowSpec;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Util;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 锁屏语音页（仅手机端在 AndroidManifest 注册，TV 端不存在这个入口）。
 *
 * 由 ChatLockWake 在「锁屏状态下点亮屏幕」时以全屏 Intent 通知拉起，显示在锁屏之上；
 * 亮屏监听可能来自 ChatLockService（用户开了「后台常驻服务」）或进程内动态接收器（默认，
 * 仅 APP 运行期间有效），两者共用这一套拉起路径，本页不关心是哪一种。
 *
 * 布局按「方便单手操作」做成上下两块：
 *  · 上半部分：频道选择条，大字、可左右滑动 / 点击切换；有新消息的频道带红点 / 数字。
 *    打开「在锁屏界面显示消息」后，上半部分扩到屏幕约 2/3，显示当前频道最近消息（字体放大）。
 *  · 下半部分：一个大圆形麦克风按钮（与交流面板语音键同一个 ic_chat_voice 图标），
 *    按住说话、松手把语音发到当前显示的频道。贴底摆放，单手拇指可及。
 *
 * 有新消息时优先自动切到新消息频道，并把选择写回 ChatConfig.channel()，
 * 使锁屏页与 APP 里的「当前频道」始终一致；用户也能随时滑动 / 点击 / 输入来手动选发送频道。
 *
 * 安全边界：只 SHOW_WHEN_LOCKED，绝不 DISMISS_KEYGUARD / requestDismissKeyguard ——
 * 用户不解锁也能发语音，但页面一关就回到系统锁屏，不能借这个页面进到 APP 内部。
 * 用户解锁（ACTION_USER_PRESENT）、熄屏、开关关闭或「自动播放语音消息」被关掉时都会自动收起。
 */
public class ChatLockActivity extends AppCompatActivity {

    private static final String TAG = "ChatLock";
    private static final int REQ_RECORD = 2101;
    private static volatile ChatLockActivity showing;
    /**
     * 页面是否真的「显示在锁屏之上、处于前台」。
     * 5.6.211 的 isShowing() 只看 showing != null && !isFinishing && !isDestroyed，
     * 熄屏 onStop 后实例还在（没被销毁），于是误判成「页面还在最前面」，
     * ChatLockWake.wake() 就跳过拉起、只发一条通知 —— 这正是「有些时候锁屏页不显示」的根因。
     * 只有 onResume 之后才算前台；onPause / onStop 一律置 false。
     */
    private volatile boolean resumed;

    private final ChatRecorder recorder = new ChatRecorder();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private TextView statusView;
    private View micButton;
    private HorizontalScrollView channelScroll;
    private LinearLayout channelStrip;
    private LinearLayout messageList;
    private ScrollView messageScroll;
    private GestureDetector fling;
    private String channel;
    private boolean showMessage;
    /** 锁屏页当前渲染出来的消息顺序（旧在上、新在下）：点语音时按它组「向下连播」队列 */
    private List<ChatMessage> displayMessages = new ArrayList<>();
    /** 按下录音瞬间锁定的发送频道：录音途中即使来了新消息，松手也必须发到按下时看到的频道 */
    private String recordingChannel;
    /** 录音期间来过别的频道新消息，先记下，等松手发完再自动切过去 */
    private String pendingAutoChannel;
    /** 本次亮屏是「有新消息」拉起的：红点要先显示出来，别一进页面就清成 0 */
    private boolean keepUnreadOnWake;
    private boolean cancelRecord;
    private float downY;
    private boolean downOnMic;
    private boolean ticking;
    private BroadcastReceiver unlock;
    private boolean unlockRegistered;
    private boolean eventRegistered;

    /**
     * 供亮屏逻辑判断锁屏页是否真的在前台。
     * 必须带 resumed：熄屏后页面只是 onStop、实例还在，此时不能算「已显示」，
     * 否则会跳过拉起（5.6.211 日志里 70 次亮屏有 57 次页面没出来，就是这个判断害的）。
     */
    public static boolean isShowing() {
        ChatLockActivity a = showing;
        return a != null && a.resumed && !a.isFinishing() && !a.isDestroyed();
    }

    /** 解锁后由服务调用：锁屏页不能继续盖在桌面上 */
    public static void finishIfShowing() {
        App.post(() -> {
            ChatLockActivity a = showing;
            if (a != null && !a.isFinishing()) a.finish();
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        // 四道守卫：TV 端、开关已关、交流整体被低配模式禁用、依赖的自动语音播报被关掉。
        // 最后一条对应设置页里的联动约束，避免用户从别处关掉播报后锁屏页还冒出来。
        if (!Util.isMobile() || !ChatConfig.lockVoice() || !LowSpec.chat() || !ChatConfig.autoPlayVoice()) {
            finish();
            return;
        }
        showing = this;
        setupLockWindow();
        showMessage = ChatConfig.showLockMessage();
        fling = new GestureDetector(this, new FlingListener());

        // 有新消息时优先自动切到新消息频道，并写回「当前频道」：锁屏页与 APP 里显示的频道保持同步。
        // 只有真的切了频道才写回；用 selectChannel（不重排已加入频道列表），
        // 否则会改变 ChatClient.currentSig() 的顺序、让 checkSettings() 误判并重连一次。
        String current = ChatConfig.channel();
        String pending = ChatLockSignal.pendingChannel();
        if (!TextUtils.isEmpty(pending) && !pending.equals(current)) {
            channel = pending;
            ChatConfig.selectChannel(pending);
        } else {
            channel = current;
        }
        ChatClient.get().ensureConnected();

        setContentView(buildUI());
        recorder.setListener(() -> runOnUiThread(() -> finishRecord(cancelRecord, true)));
        registerUnlock();
        if (!EventBus.getDefault().isRegistered(this)) {
            EventBus.getDefault().register(this);
            eventRegistered = true;
        }
        // 全屏 Intent 那条通知只负责把页面拉起来，进来就撤掉，别在通知栏留残影
        try {
            NotificationManagerCompat.from(this).cancel(Notify.CHAT_LOCK_WAKE_ID);
        } catch (Throwable ignored) {
        }
        // 本次亮屏有待查看的新消息时，先把红点 / 数字渲染出来，让用户看清是哪个频道响了。
        // 以前一进 onCreate 就 markRead，日志里就成了通知写「1 条新消息」、锁屏页显示「待查看总数=0」，
        // 红点根本没机会出现。用户手动切频道 / 按下说话 / 离开页面时才算已查看，见下方各调用点。
        keepUnreadOnWake = ChatLockSignal.total() > 0;
        if (!keepUnreadOnWake) ChatLockSignal.markRead(channel);
        refreshChannels();
        refreshMessages();
        DebugLog.d(TAG, "锁屏页显示 频道=" + (TextUtils.isEmpty(channel) ? "未选择" : channel)
                + " 显示消息=" + showMessage + " 待查看总数=" + ChatLockSignal.total());
    }

    /** 显示在锁屏之上、点亮屏幕，但不解锁。低版本用 window flag，API 27+ 再补标准方法 */
    private void setupLockWindow() {
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
    }

    /**
     * 权重式布局：
     *  · 不显示消息：频道条 weight 1 / 语音区 weight 2 → 上 1/3 大字频道、下 2/3 大按钮；
     *  · 显示消息：频道条 1 + 消息区 3 + 语音区 2 → 上部合计 2/3 显示消息、下部 1/3 是语音按钮。
     */
    private View buildUI() {
        int pad = dp(16);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF0E1218);
        root.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));

        // ---- 上半部分：频道选择条（大字、可左右滑动、红点/数字） ----
        channelScroll = new HorizontalScrollView(this);
        channelScroll.setFillViewport(true);
        channelScroll.setHorizontalScrollBarEnabled(false);
        root.addView(channelScroll, new LinearLayout.LayoutParams(-1, 0, 1));
        channelStrip = new LinearLayout(this);
        channelStrip.setOrientation(LinearLayout.HORIZONTAL);
        channelStrip.setGravity(Gravity.CENTER);
        channelStrip.setPadding(dp(10), dp(8), dp(10), dp(8));
        channelScroll.addView(channelStrip, new HorizontalScrollView.LayoutParams(-2, -1));

        // ---- 消息区：仅「在锁屏界面显示消息」打开时才占上部 2/3 ----
        if (showMessage) {
            messageScroll = new ScrollView(this);
            messageScroll.setVerticalScrollBarEnabled(false);
            root.addView(messageScroll, new LinearLayout.LayoutParams(-1, 0, 3));
            messageList = new LinearLayout(this);
            messageList.setOrientation(LinearLayout.VERTICAL);
            messageList.setPadding(pad, dp(6), pad, dp(10));
            messageScroll.addView(messageList, new ScrollView.LayoutParams(-1, -2));
        } else {
            messageScroll = null;
            messageList = null;
        }

        // ---- 下半部分：大圆形麦克风按钮贴底，单手拇指可及 ----
        LinearLayout voice = new LinearLayout(this);
        voice.setOrientation(LinearLayout.VERTICAL);
        voice.setGravity(Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        voice.setPadding(pad, dp(8), pad, dp(24));
        root.addView(voice, new LinearLayout.LayoutParams(-1, 0, 2));

        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.parseColor("#FF2B6BEF"));
        FrameLayout mic = new FrameLayout(this);
        mic.setBackground(circle);
        int size = dp(150);
        LinearLayout.LayoutParams micLp = new LinearLayout.LayoutParams(size, size);
        micLp.bottomMargin = dp(14);
        mic.setLayoutParams(micLp);
        ImageView icon = new ImageView(this);
        icon.setImageResource(R.drawable.ic_chat_voice);
        icon.setColorFilter(Color.WHITE);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams iconLp = new FrameLayout.LayoutParams(dp(60), dp(60));
        iconLp.gravity = Gravity.CENTER;
        mic.addView(icon, iconLp);
        mic.setContentDescription("按住说话");
        mic.setOnTouchListener(this::onVoiceTouch);
        micButton = mic;
        voice.addView(mic);

        statusView = new TextView(this);
        statusView.setText("按住说话 · 松开发送 · 上滑取消");
        statusView.setTextColor(0xFFDDDDDD);
        statusView.setTextSize(16);
        statusView.setGravity(Gravity.CENTER);
        voice.addView(statusView, new LinearLayout.LayoutParams(-1, -2));

        Button exit = new Button(this);
        exit.setText("返回锁屏");
        exit.setTextSize(13);
        exit.setAllCaps(false);
        exit.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams exitLp = new LinearLayout.LayoutParams(-2, -2);
        exitLp.topMargin = dp(8);
        voice.addView(exit, exitLp);

        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            v.setPadding(pad, pad + top, pad, pad + bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
        return root;
    }

    // ---------- 频道条：大字、红点/数字、左右滑动切换 ----------

    private void refreshChannels() {
        if (channelStrip == null) return;
        channelStrip.removeAllViews();
        String[] chs = ChatConfig.channels();
        Map<String, Integer> unread = ChatLockSignal.unreadMap();
        if (chs.length == 0) {
            TextView empty = new TextView(this);
            empty.setText("未加入频道");
            empty.setTextColor(0xFF8A93A0);
            empty.setTextSize(20);
            channelStrip.addView(empty);
        }
        for (String ch : chs) addChannelChip(ch, unread.containsKey(ch) ? unread.get(ch) : 0);

        // 末尾一个「＋」：手动选择 / 添加发送频道，放在频道条里，单手也够得着
        TextView add = new TextView(this);
        add.setText("＋");
        add.setTextSize(26);
        add.setTextColor(0xFF7FB2FF);
        add.setGravity(Gravity.CENTER);
        GradientDrawable addBg = new GradientDrawable();
        addBg.setCornerRadius(dp(20));
        addBg.setColor(0xFF1B2430);
        add.setBackground(addBg);
        add.setPadding(dp(18), dp(10), dp(18), dp(10));
        add.setOnClickListener(v -> chooseChannel());
        LinearLayout.LayoutParams addLp = new LinearLayout.LayoutParams(-2, -2);
        addLp.leftMargin = dp(6);
        addLp.rightMargin = dp(6);
        channelStrip.addView(add, addLp);

        scrollChannelIntoView();
    }

    private void addChannelChip(String ch, int unread) {
        boolean cur = ch.equals(channel);
        LinearLayout chip = new LinearLayout(this);
        chip.setOrientation(LinearLayout.HORIZONTAL);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setTag(ch);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(20));
        bg.setColor(cur ? 0xFF2B6BEF : 0xFF1B2430);
        chip.setBackground(bg);
        chip.setPadding(dp(20), dp(12), dp(20), dp(12));
        chip.setOnClickListener(v -> applyChannel(ch, false));

        TextView name = new TextView(this);
        name.setText(ch);
        name.setTextSize(22); // 频道选择字体大一些，锁屏上一眼看清
        name.setTextColor(cur ? Color.WHITE : 0xFFB9C6D8);
        name.setSingleLine(true);
        chip.addView(name, new LinearLayout.LayoutParams(-2, -2));

        if (unread > 0) {
            // 红点 / 数字：该频道有未查看的新消息
            TextView dot = new TextView(this);
            dot.setText(unread > 99 ? "99+" : String.valueOf(unread));
            dot.setTextSize(13);
            dot.setTextColor(Color.WHITE);
            dot.setGravity(Gravity.CENTER);
            GradientDrawable dotBg = new GradientDrawable();
            dotBg.setShape(GradientDrawable.OVAL);
            dotBg.setColor(0xFFFF3B30);
            dot.setBackground(dotBg);
            int d = dp(24);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(d, d);
            dotLp.leftMargin = dp(10);
            chip.addView(dot, dotLp);
        }
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.leftMargin = dp(6);
        lp.rightMargin = dp(6);
        channelStrip.addView(chip, lp);
    }

    /** 把当前频道滚到频道条中间，切完频道不会被一堆 chip 挤出视野 */
    private void scrollChannelIntoView() {
        if (channelScroll == null || channelStrip == null) return;
        channelScroll.post(() -> {
            for (int i = 0; i < channelStrip.getChildCount(); i++) {
                View v = channelStrip.getChildAt(i);
                if (channel != null && channel.equals(v.getTag())) {
                    int target = v.getLeft() - (channelScroll.getWidth() - v.getWidth()) / 2;
                    channelScroll.smoothScrollTo(Math.max(0, target), 0);
                    break;
                }
            }
        });
    }

    /** 左右滑动 / 点两侧切换：按已加入频道列表顺序循环；没加入过频道就直接弹选择框 */
    private void stepChannel(int delta) {
        String[] chs = ChatConfig.channels();
        if (chs.length == 0) {
            chooseChannel();
            return;
        }
        int idx = -1;
        for (int i = 0; i < chs.length; i++) if (chs[i].equals(channel)) { idx = i; break; }
        int next = ((idx < 0 ? 0 : idx + delta) % chs.length + chs.length) % chs.length;
        applyChannel(chs[next], false);
    }

    private void chooseChannel() {
        String[] chs = ChatConfig.channels();
        String[] items = new String[chs.length + 1];
        for (int i = 0; i < chs.length; i++) items[i] = chs[i] + (chs[i].equals(channel) ? "（当前）" : "");
        items[chs.length] = "＋ 输入新频道";
        new AlertDialog.Builder(this)
                .setTitle("切换频道")
                .setItems(items, (d, which) -> {
                    if (which == chs.length) inputChannel();
                    else applyChannel(chs[which], false);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void inputChannel() {
        EditText edit = new EditText(this);
        edit.setHint("输入新频道（" + ChatCrypto.channelHint() + "）");
        edit.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("输入新频道")
                .setView(edit)
                .setPositiveButton("确定", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    String err = ChatCrypto.channelRuleError(name);
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    applyChannel(name, true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void applyChannel(String name, boolean newChannel) {
        applyChannel(name, newChannel, true);
    }

    /**
     * 切到某频道并同步显示。markRead=false 只给「页面正显示时实时来了新消息」用：
     * 那种情况要让红点留在 chip 上，用户才看得到刚响的是哪个频道。
     */
    private void applyChannel(String name, boolean newChannel, boolean markRead) {
        if (name == null || name.isEmpty()) return;
        // 录音中一律不切显示频道：屏幕上的频道必须和松手要发到的频道始终一致。
        // 新消息到达时由 onChat 记到 pendingAutoChannel，等录完再兑现自动切频道。
        if (recorder.isRecording()) return;
        channel = name;
        ChatConfig.selectChannel(name); // 落盘：锁屏页与 APP 的「当前频道」同步，但不重排已加入列表
        if (newChannel) ChatClient.get().join(name); // 真正新加入的频道才需要 join；join 内部会 addChannel
        // 不调 checkSettings()：所有已加入频道在 onOpen 时 joinRooms() 已一次性订阅，
        // 切「当前频道」只是本地浏览状态，不需要重连。
        if (markRead) ChatLockSignal.markRead(name);
        refreshChannels();
        refreshMessages();
        if (statusView != null) statusView.setText("已切到频道 " + name + " · 按住说话");
        DebugLog.d(TAG, "锁屏页切频道=" + name + " 新频道=" + newChannel + " 标记已读=" + markRead);
    }

    // ---------- 消息区：显示所选频道最近消息，字体略放大 ----------

    private void refreshMessages() {
        if (!showMessage || messageList == null) return;
        messageList.removeAllViews();
        if (TextUtils.isEmpty(channel)) {
            newLine("未选择频道 · 点上方「＋」选择或添加", 0xFF8A93A0, 16);
            return;
        }
        List<ChatMessage> list;
        try {
            list = ChatDatabase.get().dao().latest(ChatCrypto.room(channel), 24);
        } catch (Throwable e) {
            list = Collections.emptyList();
        }
        if (list == null || list.isEmpty()) {
            newLine("暂无消息 · 按住下方按钮发一条语音", 0xFF8A93A0, 16);
            return;
        }
        List<ChatMessage> asc = new ArrayList<>(list);
        Collections.reverse(asc); // latest() 是降序，页面要旧在上、新在下
        displayMessages = asc;
        for (ChatMessage m : asc) {
            String plain = m.getPlain(); // 明文只在内存里，不落库
            String body = ChatClient.summary(m);
            // 语音行可点：点击播出该条，并按设置里的「自动播放语音消息」总开关决定是否自动向下连播
            boolean voice = "voice".equals(m.kind) && !TextUtils.isEmpty(m.fileId) && !TextUtils.isEmpty(m.channel);
            newLine(nickOf(plain, m.mine) + "：" + body + (voice ? "  ▶" : ""),
                    m.mine ? 0xFF7FB2FF : Color.WHITE, 18, voice ? m : null);
        }
        if (messageScroll != null) messageScroll.post(() -> messageScroll.fullScroll(View.FOCUS_DOWN));
    }

    /**
     * 锁屏页点击某条语音消息（马先生 2026-12-15）：播出这一条；并且按设置里
     * 「自动播放语音消息（任何状态下）」总开关决定是否**自动向下连播**后续语音。
     * 开关开着 → 从这条起往后收「其他人发的语音」组成队列走 playChain（与交流页 playVoice 同口径）；
     * 关着 → 只单条播放，不自动往下。再点正在播的这条 = 停止（与交流页一致）。
     * 锁屏页只在手机端注册，TV 端无此入口。
     */
    private void playLockVoice(ChatMessage m) {
        if (m == null) return;
        ChatVoicePlayer player = ChatVoicePlayer.get();
        if (player.isPlaying(m)) {
            player.stop();
            return;
        }
        // 总开关关着：只播这一条，不自动向下
        if (!ChatConfig.autoPlayVoice()) {
            player.play(m);
            return;
        }
        // 自己发的语音只单条播放，不参与向下连播（与交流页 playVoice 口径一致），
        // 否则 queue.get(0) 会变成后面第一条别人的语音，点 A 却播了 B
        if (ChatAdapter.isMine(m, m.getPlain())) {
            player.play(m);
            return;
        }
        int start = -1;
        for (int i = 0; i < displayMessages.size(); i++) {
            ChatMessage x = displayMessages.get(i);
            if (x == m || (m.id != null && m.id.equals(x.id))) { start = i; break; }
        }
        if (start < 0) {
            player.play(m);
            return;
        }
        // 队列是锁屏页当前这 24 条消息的快照：往下只收「其他人发的语音」，
        // 文字 / 附件 / 自己发的语音跳过，与交流页的连播口径保持一致。
        List<ChatMessage> queue = new ArrayList<>();
        for (int i = start; i < displayMessages.size() && queue.size() < 100; i++) {
            ChatMessage x = displayMessages.get(i);
            if (x == null || !"voice".equals(x.kind)) continue;
            if (ChatAdapter.isMine(x, x.getPlain())) continue;
            if (TextUtils.isEmpty(x.fileId) || TextUtils.isEmpty(x.channel)) continue;
            queue.add(x);
        }
        if (queue.isEmpty()) player.play(m);
        else if (queue.size() == 1) player.play(queue.get(0));
        else player.playChain(queue);
        DebugLog.d("Chat", "锁屏页点击语音：连播条数=" + queue.size());
    }

    private void newLine(String text, int color, int size) {
        newLine(text, color, size, null);
    }

    private void newLine(String text, int color, int size, ChatMessage voice) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size); // 消息字体稍放大，锁屏上不用凑近看
        t.setTextColor(color);
        t.setPadding(dp(4), dp(7), dp(4), dp(7));
        t.setMaxLines(3);
        t.setEllipsize(TextUtils.TruncateAt.END);
        if (voice != null) {
            t.setFocusable(true);
            t.setOnClickListener(v -> playLockVoice(voice));
        }
        messageList.addView(t, new LinearLayout.LayoutParams(-1, -2));
    }

    private String nickOf(String plain, boolean mine) {
        String nick = "";
        try {
            nick = new JSONObject(plain == null ? "" : plain).optString("nick", "").trim();
        } catch (Throwable ignored) {
        }
        if (nick.length() > 12) nick = nick.substring(0, 12) + "…";
        return nick.isEmpty() ? (mine ? "我" : "匿名") : nick;
    }

    // ---------- 左右滑动切频道：Activity 层旁路监听，不抢子 View 的点击 / 按住说话 ----------

    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) downOnMic = isOnMic(ev);
        if (fling != null) fling.onTouchEvent(ev);
        return super.dispatchTouchEvent(ev);
    }

    private boolean isOnMic(MotionEvent ev) {
        if (micButton == null) return false;
        Rect r = new Rect();
        if (!micButton.getGlobalVisibleRect(r)) return false;
        return r.contains((int) ev.getRawX(), (int) ev.getRawY());
    }

    private class FlingListener extends GestureDetector.SimpleOnGestureListener {
        @Override
        public boolean onDown(MotionEvent e) {
            return true;
        }

        @Override
        public boolean onFling(MotionEvent e1, MotionEvent e2, float velocityX, float velocityY) {
            if (e1 == null || e2 == null) return false;
            if (recorder.isRecording() || downOnMic) return false; // 录音中 / 按住麦克风时不切频道
            float dx = e2.getX() - e1.getX();
            float dy = e2.getY() - e1.getY();
            if (Math.abs(dx) < dp(70) || Math.abs(dx) < Math.abs(dy) * 1.4f) return false;
            stepChannel(dx < 0 ? 1 : -1); // 左滑下一个、右滑上一个
            return true;
        }
    }

    // ---------- 新消息事件：优先自动切到新消息频道 ----------

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onChat(ChatEvent e) {
        if (e.getType() == ChatEvent.Type.MESSAGE) {
            ChatMessage m = e.getMessage();
            if (m == null) return;
            String ch = m.channel;
            if (!TextUtils.isEmpty(ch) && !ch.equals(channel)) {
                if (recorder.isRecording()) {
                    // 录音途中不自动切频道：切了会让用户看到的频道和实际发送频道不一致。
                    // 先记下来等松手发完再切，红点 / 消息照常刷新，不会漏掉新消息提醒。
                    pendingAutoChannel = ch;
                    refreshChannels();
                    refreshMessages();
                } else {
                    // 实时到达的新消息：优先自动切到它所在频道；不清红点，让新消息标识显示出来
                    applyChannel(ch, false, false);
                }
            } else {
                refreshChannels();
                refreshMessages();
            }
        } else if (e.getType() == ChatEvent.Type.CLEARED) {
            ChatLockSignal.clear(e.getChannel());
            refreshChannels();
            refreshMessages();
        }
    }

    // ---------- 按住说话：复用交流面板同一套录音与发送链路 ----------

    private boolean onVoiceTouch(View v, MotionEvent event) {
        // 正在播放语音消息时不能录音：闪红返回，不进入录音（马先生 2026-12-15，模仿对讲机）。
        // 只在「准备按下」这一刻拦：录音已开始后松手/上滑的事件不能被吞，否则停不下来。
        if (event.getAction() == MotionEvent.ACTION_DOWN && !recorder.isRecording()
                && ChatVoicePlayer.get().isBusy()) {
            Toast.makeText(this, "正在播放语音，暂不能录音", Toast.LENGTH_SHORT).show();
            v.animate().alpha(0.3f).setDuration(90)
                    .withEndAction(() -> v.animate().alpha(1f).setDuration(90).start()).start();
            return true;
        }
        if (TextUtils.isEmpty(channel)) {
            if (event.getAction() == MotionEvent.ACTION_DOWN) {
                Toast.makeText(this, "请先选择频道", Toast.LENGTH_SHORT).show();
                chooseChannel();
            }
            return true;
        }
        switch (event.getAction()) {
            case MotionEvent.ACTION_DOWN:
                downY = event.getY();
                cancelRecord = false;
                // 用户已经对着当前频道按下说话 = 看过它了，清掉这一频道的红点（其它频道保留）
                if (keepUnreadOnWake) {
                    ChatLockSignal.markRead(channel);
                    refreshChannels();
                }
                startRecord();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (recorder.isRecording()) {
                    boolean over = downY - event.getY() > dp(60);
                    if (over != cancelRecord) {
                        cancelRecord = over;
                        updateMic(over);
                    }
                }
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (recorder.isRecording()) finishRecord(cancelRecord || event.getAction() == MotionEvent.ACTION_CANCEL, false);
                return true;
            default:
                return true;
        }
    }

    private void startRecord() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.RECORD_AUDIO}, REQ_RECORD);
            statusView.setText("需要录音权限，授权后再按住说话");
            return;
        }
        if (recorder.start(this)) {
            recordingChannel = channel; // 按下瞬间锁定发送频道
            statusView.setText("录音中 00:00 · 松开发送 · 上滑取消");
            updateMic(false);
            startTick();
            DebugLog.d(TAG, "锁屏页开始录音 频道=" + channel);
        } else {
            statusView.setText("无法启动录音，请检查麦克风是否被占用");
        }
    }

    private void finishRecord(boolean cancel, boolean auto) {
        if (!recorder.isRecording()) return;
        stopTick();
        File file = recorder.getOutput();
        int seconds = recorder.stop();
        // 松手时用按下瞬间锁定的频道，不用当前 channel：录音途中可能已经自动切到新消息频道，
        // 直接用 channel 会把语音发到用户根本没对着说话的那个频道。
        final String voiceChannel = TextUtils.isEmpty(recordingChannel) ? channel : recordingChannel;
        recordingChannel = null;
        updateMic(false);
        if (cancel || seconds <= 0) {
            if (file != null && file.exists()) file.delete();
            statusView.setText(cancel ? "已取消" : auto ? "录音未完成，请重试" : "说话时间太短，请按住再久一点");
            flushPendingAutoChannel();
            return;
        }
        statusView.setText("发送中…");
        final File voiceFile = file;
        final int voiceSeconds = seconds;
        new Thread(() -> {
            ChatManager.SendResult r = ChatManager.get().sendVoiceFile(voiceChannel, voiceFile, voiceSeconds);
            DebugLog.d(TAG, "锁屏页语音发送 ok=" + r.ok + " code=" + r.code + " 秒数=" + voiceSeconds + " 频道=" + voiceChannel);
            if (voiceFile != null && voiceFile.exists()) voiceFile.delete(); // 明文发完即删
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                statusView.setText(r.ok ? "已发送语音 " + voiceSeconds + " 秒 · 频道 " + voiceChannel
                        : failMessage(r));
                flushPendingAutoChannel();
            });
        }, "chat-lock-voice-send").start();
    }

    /** 松手发完再兑现「有新消息优先自动切频道」：录音中不切，页面已销毁也不切 */
    private void flushPendingAutoChannel() {
        String pending = pendingAutoChannel;
        pendingAutoChannel = null;
        if (TextUtils.isEmpty(pending) || recorder.isRecording()) return;
        if (isFinishing() || isDestroyed()) return;
        if (!pending.equals(channel)) applyChannel(pending, false, false);
    }

    private String failMessage(ChatManager.SendResult r) {
        if (r == null) return "发送失败，请检查交流服务器连接后重试";
        if ("OFFLINE".equals(r.code)) return "交流服务器未连接，语音未发送，请检查网络后重试";
        if ("TOO_LARGE".equals(r.code)) return "语音超过服务端限额" + (r.limit > 0 ? "（上限 " + (r.limit / 1024 / 1024) + " MB）" : "");
        if ("RATE_LIMIT".equals(r.code)) return "发送太频繁，请稍后再试";
        if ("EXCEPTION".equals(r.code)) return "发送异常，请检查网络后重试";
        return "发送失败，请检查交流服务器连接后重试";
    }

    private void updateMic(boolean cancel) {
        if (micButton == null) return;
        GradientDrawable bg = (GradientDrawable) micButton.getBackground();
        bg.setColor(Color.parseColor(cancel ? "#FF8A8A8A" : recorder.isRecording() ? "#FFF04C4C" : "#FF2B6BEF"));
        statusView.setText(cancel ? "松开取消" : recorder.isRecording() ? statusView.getText() : "按住说话 · 松开发送 · 上滑取消");
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!recorder.isRecording() || isFinishing() || isDestroyed()) {
                ticking = false;
                return;
            }
            int sec = recorder.elapsedSec();
            statusView.setText((cancelRecord ? "松开取消" : "录音中 " + String.format("%02d:%02d", sec / 60, sec % 60))
                    + " · 松开发送 · 上滑取消");
            if (ticking) handler.postDelayed(this, 250);
        }
    };

    private void startTick() {
        if (ticking) return;
        ticking = true;
        handler.post(tick);
    }

    private void stopTick() {
        ticking = false;
        handler.removeCallbacks(tick);
    }

    /** 解锁广播：服务没起来时也能自己收起，避免解锁后盖在桌面上 */
    private void registerUnlock() {
        unlock = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ctx, Intent intent) {
                if (Intent.ACTION_USER_PRESENT.equals(intent == null ? null : intent.getAction())) finish();
            }
        };
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(unlock, new IntentFilter(Intent.ACTION_USER_PRESENT), Context.RECEIVER_NOT_EXPORTED);
            } else {
                registerReceiver(unlock, new IntentFilter(Intent.ACTION_USER_PRESENT));
            }
            unlockRegistered = true;
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(req, permissions, grantResults);
        if (req == REQ_RECORD) {
            boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            Toast.makeText(this, ok ? "已获得录音权限，请再按住说话" : "需要录音权限才能发语音", Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true; // 只有真正回到前台才算「锁屏页已显示」，见字段说明
        // 亮屏时用 REORDER_TO_FRONT 复用已有实例，不会走 onCreate；这里重设一次窗口标志，
        // 防止部分 ROM 熄屏后把 SHOW_WHEN_LOCKED / TURN_SCREEN_ON 重置掉，页面显示不出来。
        setupLockWindow();
        // 设置页可能刚改过「在锁屏界面显示消息」，或 APP 从后台回到锁屏页：按最新配置重建 / 刷新
        boolean nowShow = ChatConfig.showLockMessage();
        if (nowShow != showMessage) {
            showMessage = nowShow;
            setContentView(buildUI());
        }
        // 本次是「有新消息」拉起的，onResume 不抢着清红点；用户自己看过之后由下方交互 / onStop 清
        if (!keepUnreadOnWake) ChatLockSignal.markRead(channel);
        refreshChannels();
        refreshMessages();
    }

    @Override
    protected void onPause() {
        resumed = false; // 一旦失去前台就不再算「已显示」，下次亮屏必须重新拉起
        super.onPause();
    }

    @Override
    protected void onStop() {
        resumed = false;
        // 按住说话中途按 Home / 来电 / 熄屏：一律终止录音不发送，别在后台自动发出用户没确认的语音
        if (recorder.isRecording()) {
            recorder.cancel();
            stopTick();
            DebugLog.d(TAG, "锁屏页录音取消：页面离开前台");
        }
        recordingChannel = null;
        pendingAutoChannel = null;
        // 点亮屏幕这一趟结束了（熄屏 / 解锁 / 按 Home）：当前频道算已查看，红点清掉，
        // 其它频道没看过的继续保留，下次亮屏还能提醒。
        if (!TextUtils.isEmpty(channel)) ChatLockSignal.markRead(channel);
        keepUnreadOnWake = false;
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        stopTick();
        if (recorder.isRecording()) recorder.cancel();
        if (eventRegistered) {
            try {
                EventBus.getDefault().unregister(this);
            } catch (Throwable ignored) {
            }
            eventRegistered = false;
        }
        if (unlockRegistered && unlock != null) {
            try {
                unregisterReceiver(unlock);
            } catch (Throwable ignored) {
            }
        }
        resumed = false;
        if (showing == this) showing = null;
        super.onDestroy();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
