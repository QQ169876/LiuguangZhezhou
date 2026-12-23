package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.setting.LowSpec;
import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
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

    /**
     * 交流界面前台计数：交流页与交流设置页共用，onStart/onStop 配对增减。
     * 比 App.activity() 稳——后者在页面切换窗口期会短暂为 null，容易把「人还在交流页」误判成「不在」，
     * 从而漏出提示音或系统通知。计数 > 0 就一律静默，两个页面互相切换时也不会出现空档。
     */
    private static final java.util.concurrent.atomic.AtomicInteger showing = new java.util.concurrent.atomic.AtomicInteger();

    public static void enterChatPage() { showing.incrementAndGet(); }
    /** 不低于 0：异常生命周期下 onStop 多调一次也不会把后续的前台状态算错 */
    public static void leaveChatPage() { showing.updateAndGet(n -> Math.max(0, n - 1)); }
    public static boolean isChatPageShowing() { return showing.get() > 0; }

    public static void start(Activity activity) {
        if (!LowSpec.chat()) { LowSpec.block(activity); return; }
        Intent i = new Intent(activity, ChatActivity.class);
        // 交流页只保留一个实例：反复从首页 / 通知 / 浮层进入时把已有页面提到前台复用，
        // 不新建、不叠栈，按返回也不会看到上一个交流页残留的「历史界面」。
        // 用 REORDER_TO_FRONT 而不是 CLEAR_TOP，保留原有返回栈（播放页 / 首页不会被清掉）。
        i.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        activity.startActivity(i);
    }

    private RecyclerView list;
    private ChatAdapter adapter;
    /** 界面风格相关引用：只用于换皮，不参与任何点击与焦点链逻辑 */
    private LinearLayout rootView;
    private final List<ImageButton> styleIcons = new ArrayList<>();
    private String appliedStyle;
    private TextView channelView;
    private EditText input;
    private String channel;
    private long before;
    /** 刚清过交流缓存：回到前台时重绘首屏并重新拉一页，仅此一次 */
    private boolean pendingReload;
    /** 本轮页面生命周期里已用本机记录兜底重绘过一次，避免反复读库 */
    private boolean localRedrawDone;
    /** 进程内「列表为空重绘首屏」的冷却时刻：来回切页面别反复刷（12-16 老投影显示混乱） */
    private static long lastLocalRedraw;
    /** 语音连播时把列表滚到当前正在播的那条；强引用留在 Activity，播放器里只存弱引用 */
    private ChatVoicePlayer.ChainListener voiceChainListener;
    /** 当前播放中的语音 id（倒计时（小数点后一位）用） */
    private String lastPlayingId;
    /** 播放期间每 100ms（一位小数粒度）直接改当前气泡的文字，不整表刷新、不动滚动位置 */
    private final Runnable voiceTick = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed() || adapter == null || lastPlayingId == null) return;
            int remain = com.fongmi.android.tv.chat.ChatVoicePlayer.get().playingRemainMs();
            if (remain < 0) {
                // 还没真正开播（下载/解密/prepareAsync 中）：这一拍不显示，但必须续拍，
                // 否则倒计时永远起不来（mediaPlayer.isPlaying 在 start() 之前恒为 false）
                com.fongmi.android.tv.App.post(this, 100);
                return;
            }
            List<ChatMessage> all = adapter.items();
            for (int i = 0; i < all.size(); i++) {
                ChatMessage m = all.get(i);
                if (m == null || !lastPlayingId.equals(m.id)) continue;
                RecyclerView.ViewHolder vh = list.findViewHolderForAdapterPosition(i);
                if (vh instanceof ChatAdapter.VH) {
                    TextView t = ((ChatAdapter.VH) vh).text;
                    t.setText(String.format(java.util.Locale.US, "%.1f\u2033", remain / 1000f));
                    // 列表重绑（新消息合并 / refreshVoice）会清掉 item 焦点，借这一拍补回来；
                    // 但用户把焦点放在顶栏/底栏（尤其发完消息聚焦输入框，马先生 2026-12-15）
                    // 或翻到列表里别的条时都不抢，只在列表内无焦点 / 焦点仍属当前播放条时补回来
                    if (com.fongmi.android.tv.utils.Util.isLeanback() && !vh.itemView.isFocused()) {
                        View focused = getCurrentFocus();
                        View f = list.findFocus();
                        boolean inBar = focused != null && focused != list && f == null;
                        if (!inBar && (f == null || f == vh.itemView)) vh.itemView.requestFocus();
                    }
                }
                break;
            }
            com.fongmi.android.tv.App.post(this, 100);
        }
    };
    private Button voiceBtn;
    private ImageButton switchBtn;
    /** TV 端图标型语音按钮：点一下开始录、再点一下停止发送（遥控器没有按住说话） */
    private ImageButton tvVoiceBtn;
    // 手机端是小图标 ImageButton、TV 端是文字 Button，两者只用到 View.setVisibility
    private View sendBtn;
    private LinearLayoutManager layoutManager;
    private boolean voiceMode;
    private boolean imeShown;
    private final ChatRecorder recorder = new ChatRecorder();
    private boolean cancelRecord;
    private float downY;

    // 微信式录音浮层（仅手机端）：按住说话时居中显示，随音量跳动、计时、上滑变红取消
    private View recordOverlay;
    private TextView recordTime;
    private TextView recordTip;
    private View recordMic;
    private LinearLayout recordBars;
    private final Handler recordHandler = new Handler(Looper.getMainLooper());
    private boolean recordTicking;
    private final Runnable recordTick = new Runnable() {
        @Override
        public void run() {
            if (!recorder.isRecording() || recordOverlay == null) {
                recordTicking = false;
                return;
            }
            int sec = recorder.elapsedSec();
            recordTime.setText(String.format("%02d:%02d", sec / 60, sec % 60));
            int left = ChatRecorder.maxSec() - sec;
            if (!cancelRecord && left <= 10) {
                recordTip.setText("还可录 " + Math.max(0, left) + " 秒");
                recordTip.setTextColor(Color.parseColor("#FFC7C7"));
            }
            // 音量条：7 档，幅值映射到 0..7，随说话跳动
            int amp = recorder.amplitude();
            int level = Math.min(7, (int) (Math.sqrt(Math.max(0, amp)) / 12));
            for (int i = 0; i < recordBars.getChildCount(); i++) {
                View bar = recordBars.getChildAt(i);
                bar.setAlpha(i < level ? 1f : 0.25f);
                bar.setScaleY(i < level ? (0.45f + 0.55f * (i + 1) / 7f) : 0.4f);
            }
            recordHandler.postDelayed(this, 80);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!LowSpec.chat()) { finish(); return; }
        EventBus.getDefault().register(this);
        // 达到 60 秒上限自动结束：必须尊重用户此刻是否已上滑到取消区，不能无条件发送。
        // 旧版硬编码 finishRecord(false)，用户已经上滑「松开取消」仍会把语音发出去。
        recorder.setListener(() -> runOnUiThread(() -> finishRecord(cancelRecord, true)));
        channel = restoreChannel();
        buildUI();
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "进入交流页 频道=" + channel + " TV=" + Util.isLeanback());
        if (!TextUtils.isEmpty(channel)) loadHistory();
        else chooseChannel();
    }

    /**
     * 恢复最后所在频道：chat_channel 现在是本机独有、不会被同步覆盖，正常情况下直接命中。
     * 兜底：万一旧数据或主动退出把当前频道清空，就回落到「已加入频道列表」里最近的一个
     * （addChannel 每次把新频道放最前），并立刻固化，避免每次进入都弹「加入频道」。
     */
    private String restoreChannel() {
        String cur = ChatConfig.channel();
        if (!TextUtils.isEmpty(cur)) return cur;
        for (String c : ChatConfig.channels()) {
            if (ChatCrypto.validChannel(c)) {
                ChatConfig.channel(c);
                return c;
            }
        }
        return "";
    }

    @Override
    protected void onStart() {
        super.onStart();
        enterChatPage();
    }

    @Override
    protected void onStop() {
        leaveChatPage();
        // 按住说话时按 Home / 来电 / 锁屏 / 切应用：Activity 只是 stop、不会 destroy，
        // 旧版录音会继续跑，60 秒后在后台自动发出一条用户根本没松手确认的语音。
        // 页面离开前台一律终止录音（不发送），并把浮层与按钮状态清理干净。
        abortRecord();
        // 手动连播只在交流页前台有意义：切走 / 锁屏 / 打开图片查看器都停掉，不在后台一直念。
        // 只停连播，不碰自动播放的单条语音（那按「自动播放语音消息」总开关在后台照常播）。
        ChatVoicePlayer.get().stopChain();
        super.onStop();
    }

    /** 终止未完成的录音：不发送，只清理状态 */
    private void abortRecord() {
        if (!recorder.isRecording()) return;
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音取消：页面离开前台");
        recorder.cancel();   // 会删掉尚未移交的临时明文文件
        hideRecordOverlay();
        resetVoiceBtn();
        updateTvVoiceBtn(false);
        cancelRecord = false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 蓝牙耳机可能进页面后才连上：回前台时重新判一次麦克风，顺手把语音图标放出来
        if (tvVoiceBtn != null) tvVoiceBtn.setVisibility(ChatMic.available() ? View.VISIBLE : View.GONE);
        // 从交流设置页改了风格、或系统暗 / 亮配色切换回到本页时即时换肤
        applyStyle();
        onEnterForeground();
    }

    /**
     * 单实例复用（onNewIntent）或重新回到前台时共用：撤通知、清未读、确保连接。
     * 频道可能在交流设置页被切换 / 同步落地，顺手对齐一次；列表本身保留，不做整表重建。
     */
    private void onEnterForeground() {
        // 交流页是 REORDER_TO_FRONT|SINGLE_TOP 复用的：onNewIntent 不会重新 buildUI、不会重注册
        // ChainListener；旧实例 onDestroy 还可能晚到把新页的 listener 抹掉。这里幂等补注册，
        // 并重放「此刻正在播」的状态 —— 哪怕语音是在没开交流页时自动播起来的，进页也能接上
        // 倒计时与聚焦（马先生 2026-12-15：TV 版/手机版都没有播放效果、没有自动聚焦）。
        if (voiceChainListener != null) {
            ChatVoicePlayer.get().setChainListener(voiceChainListener);
            String playing = ChatVoicePlayer.get().playingId();
            if (playing != null) voiceChainListener.onPlaying(playing);
        }
        // 打开交流页就撤掉通知栏里挂着的交流消息：系统通知和提示音一样，
        // 都只是「用户不在交流界面」时提醒看新消息用的，人已经在这儿了就不该继续占着通知栏。
        com.fongmi.android.tv.utils.Notify.cancelChat();
        // 只要打开交流界面就消除首页未读角标：不要求逐条查看，仅作「有新消息」提醒
        if (ChatConfig.unread() > 0) {
            ChatConfig.clearUnread();
            ChatEvent.unread();
        }
        // 频道可能在交流设置页被切换 / 同步落地，顺手对齐一次；列表本身保留，不做整表重建。
        // 只在配置里真的有频道且和当前不同时才切，避免把「退出频道」后主动清空的空态又填回去。
        String cur = ChatConfig.channel();
        boolean switched = !TextUtils.isEmpty(cur) && !cur.equals(channel);
        if (switched) {
            channel = cur;
            channelView.setText(TextUtils.isEmpty(channel) ? "未选择频道 ▾" : channel + " ▾");
            adapter.set(new ArrayList<ChatMessage>());
            if (!TextUtils.isEmpty(channel)) loadHistory();
        }
        // 断线时立即重连并补拉；已连接则是幂等的设置检查
        ChatClient.get().ensureConnected();
        // 人已经进交流页看过这个频道了：锁屏页的同频道待查看数 / 红点一并清掉，
        // 否则下次亮屏全屏通知还挂着「N 条新消息」，锁屏页频道条上的红点也永远不消。
        // 只清当前频道，别的频道没看过就继续留着（与锁屏页「其它频道红点保留」一致）。
        if (!TextUtils.isEmpty(channel)) ChatLockSignal.markRead(channel);
        // 页面被系统回收后重建、历史回包早于本页注册 EventBus、或服务端回了空历史时，
        // 列表会空着不重绘。只读本机聊天库补一次首屏，不发 pull，避免每次进页面多一次历史请求。
        // 每轮页面生命周期最多一次，正常进出（列表非空）完全不触发。
        // 12-16：老投影上来回切页面时每次都判「列表为空」重绘首屏，看着像内容反复刷。
        // 加一个进程内 3 秒冷却：同一轮进出不重复重绘；页面真被系统回收重建时仍会补一次。
        long now = android.os.SystemClock.elapsedRealtime();
        if (!localRedrawDone && !pendingReload && adapter != null && adapter.getItemCount() == 0
                && !TextUtils.isEmpty(channel) && now - lastLocalRedraw >= 3000L) {
            localRedrawDone = true;
            lastLocalRedraw = now;
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "列表为空，本机记录重绘首屏");
            reloadLocalOnly();
        }
        // 只在「刚清过缓存」时补拉一次：清缓存让列表空了，用户返回本页时用本地记录重绘首屏，
        // 并向服务端重新拉一页。其它情况不重复 pull，避免每次进入页面都多发一次历史请求。
        if (pendingReload && !TextUtils.isEmpty(channel)) {
            pendingReload = false;
            localRedrawDone = true;
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "清缓存后回到前台，重绘首屏");
            loadHistory();
        }
    }

    /**
     * TV 遥控器「菜单键」改绑为发送功能键（马先生 2026-12-15）：在交流主界面按下菜单键，
     * 直接触发其绑定的「发送」按钮。沿用项目其它页面的 KeyUtil.isMenuKey 口径（ACTION_UP），
     * 只在 TV 端生效；消费掉按键，别再让系统弹菜单。焦点在列表 / 输入框 / 任何按钮上都有效，
     * 所以挂在 Activity 的 dispatchKeyEvent，而不是输入框的 OnKeyListener。
     */
    @Override
    public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (com.fongmi.android.tv.utils.Util.isLeanback()
                && com.fongmi.android.tv.utils.KeyUtil.isMenuKey(event) && sendBtn != null) {
            sendBtn.performClick();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    /** 系统暗 / 亮配色实时切换时即时换肤（仅当 Activity 未因 uiMode 重建时走到这里） */
    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applyStyle();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // 复用同一个交流页：不重新 buildUI、不重新拉首屏，避免叠出一串「历史界面」
        onEnterForeground();
    }

    @Override
    protected void onDestroy() {
        EventBus.getDefault().unregister(this);
        ChatVoicePlayer.get().clearChainListener(voiceChainListener); // 只抹自己注册的，别误清新页的
        voiceChainListener = null;
        com.fongmi.android.tv.App.removeCallbacks(voiceTick); // 倒计时（小数点后一位）别跟着页面泄漏
        com.fongmi.android.tv.App.removeCallbacks(focusTask); // TV 聚焦链也别跟着页面泄漏
        focusTargetPos = -1;
        recordHandler.removeCallbacks(recordTick);
        recordTicking = false;
        recorder.cancel();
        super.onDestroy();
    }

    private void buildUI() {
        boolean tv = Util.isLeanback();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(tv ? 24 : 12);
        root.setPadding(pad, pad, pad, pad);
        rootView = root;
        setContentView(root);

        // 手机端透明状态栏：顶栏「更多/管理」会被状态栏盖住，按系统栏 inset 把整体内容下移
        // 两端都要避让输入法（马先生 2026-12-15：TV 版键盘弹出也会遮挡消息界面）：
        // TV 上 statusBars/navigationBars 通常为 0，ime 为真时 bottom 才有值，不会引入多余 padding。
        applyInsets(root, pad);

        // 录音状态浮层：手机端按住说话、TV 端点击式录音都要显示（马先生 2026-12-15：
        // TV 点下去没提示、不知道开没开始 / 结没结束，得给时长动画和明确文案）。
        buildRecordOverlay();

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        channelView = new TextView(this);
        channelView.setId(View.generateViewId());
        channelView.setTextSize(tv ? 20 : 16);
        channelView.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        channelView.setText(TextUtils.isEmpty(channel) ? "未选择频道 ▾" : channel + " ▾");
        // 频道号本身即下拉列表：点一下列出已加入频道，直接选就切过去；
        // 「加入频道」放到管理里，避免误触新建（马先生 2026-12-02）。
        channelView.setOnClickListener(v -> switchChannel());
        top.addView(channelView);

        // 顶栏改为图标：更多(三点) / 管理(加号) / 设置(齿轮)，与底栏小图标同款、省地方
        ImageButton more = iconButton(R.drawable.ic_chat_more, "更多");
        more.setOnClickListener(v -> {
            if (before > 0) ChatClient.get().pull(channel, before);
        });
        top.addView(more);

        ImageButton manage = iconButton(R.drawable.ic_chat_add, "管理");
        manage.setOnClickListener(v -> manageChannels());
        top.addView(manage);

        // 交流窗口内的设置快捷入口：与 APP 整体设置里的「交流设置」指向同一个页面
        ImageButton setting = iconButton(R.drawable.ic_chat_setting, "设置");
        setting.setOnClickListener(v -> ChatSettingActivity.start(this));
        top.addView(setting);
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

            @Override
            public void setting(ChatMessage m) {
                onSettingClick(m);
            }
        });
        list.setAdapter(adapter);
        // 连播每换一条就把列表滚到它，用户能看见正在听的是哪一条（不改动列表数据）
        voiceChainListener = new ChatVoicePlayer.ChainListener() {
            @Override
            public void onChainItem(ChatMessage m) {
                if (m == null || isFinishing() || isDestroyed() || adapter == null) return;
                // 连播换条时自动滚到当前条，用户能看见正在听的是哪一条（不改动列表数据）
                List<ChatMessage> all = adapter.items();
                for (int i = 0; i < all.size(); i++) {
                    ChatMessage x = all.get(i);
                    if (x == m || (m.id != null && m.id.equals(x.id))) {
                        revealPlaying(i);
                        break;
                    }
                }
            }

            @Override
            public void onPlaying(String id) {
                if (isFinishing() || isDestroyed() || adapter == null) return;
                com.fongmi.android.tv.App.removeCallbacks(voiceTick);
                if (id == null) {
                    // 播完 / 停掉 / 连播结束：把最后那条恢复成静态时长
                    com.fongmi.android.tv.App.removeCallbacks(focusTask);
                    focusTargetPos = -1;
                    if (lastPlayingId != null) adapter.refreshVoice(lastPlayingId);
                    lastPlayingId = null;
                    return;
                }
                if (lastPlayingId != null && !lastPlayingId.equals(id)) adapter.refreshVoice(lastPlayingId);
                lastPlayingId = id;
                // 补一次滚动：自动播放单条（playAuto）不走 onChainItem，也能看见正在播的那条
                List<ChatMessage> all = adapter.items();
                for (int i = 0; i < all.size(); i++) {
                    ChatMessage x = all.get(i);
                    if (x != null && id.equals(x.id)) {
                        revealPlaying(i);
                        break;
                    }
                }
                com.fongmi.android.tv.App.post(voiceTick, 100); // 倒计时（小数点后一位）开始
            }
        };
        ChatVoicePlayer.get().setChainListener(voiceChainListener);
        list.setLayoutParams(new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1));
        root.addView(list);

        // 12-17：客户端版本低于服务端最低需求时，交流页内也留一条常驻提示
        // （启动时的强制更新弹窗可能已被用户关掉，进页面仍要知道为什么收发不了）
        if (ChatClient.get().isChatClientTooOld()) {
            TextView tip = new TextView(this);
            tip.setText(com.fongmi.android.tv.R.string.chat_min_version_msg);
            tip.setTextColor(0xFFFF4444);
            tip.setTextSize(13);
            tip.setPadding(dp(12), dp(6), dp(12), dp(6));
            root.addView(tip);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "交流页显示最低版本提示：本机版本过低");
        }

        LinearLayout bottom = new LinearLayout(this);
        bottom.setOrientation(LinearLayout.HORIZONTAL);
        bottom.setGravity(Gravity.CENTER_VERTICAL);
        // 手机端底栏留白：发送键不贴屏幕右缘，留出点击热区
        if (!tv) bottom.setPadding(0, dp(6), dp(6), dp(6));

        if (!tv) {
            // 仿微信：左侧一个方形小图标，在「文字输入(显示语音图标)」与「按住说话(显示键盘图标)」之间切换
            switchBtn = new ImageButton(this);
            switchBtn.setId(View.generateViewId());
            switchBtn.setImageResource(R.drawable.ic_chat_voice);
            switchBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
            switchBtn.setPadding(dp(6), dp(6), dp(6), dp(6));
            int sz = dp(40);
            switchBtn.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
            switchBtn.setContentDescription("切换到语音");
            switchBtn.setOnClickListener(v -> toggleVoiceMode());
            styleIcons.add(switchBtn);
            bottom.addView(switchBtn);
        }

        input = new EditText(this);
        input.setId(View.generateViewId());
        // 12-16 马先生：空文本框加提示「按 菜单 键发送」（去掉两次 OK 后 TV 端的发送引导）。
        // hint 只在输入框为空时显示，有文字自动消失；手机端没有菜单键，保持原文案。
        input.setHint(tv ? "输入消息（按 菜单 键发送）" : "输入消息");
        input.setLayoutParams(new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        // 12-16 马先生：去掉「连按两次 OK 发送」。TV 端不再消费确定键，让它回归系统默认
        // （弹出输入法 / 正常输入），输入框就能拉起系统键盘了。发送仍有底栏「发送」按钮与
        // 「菜单键」两条路（见 dispatchKeyEvent），不丢功能。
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

        // 底栏小图标：两端都用 iconButton（马先生 2026-12-14 把 TV 的文字按钮也换成图标）。
        // 手机端左侧另有「语音 / 键盘」切换键；TV 端语音键放在发送与附件中间，
        // 遥控器焦点链按「输入框 → 发送 → 语音 → 附件」串成闭环。
        if (tv) {
            // TV 底栏也全用小图标（马先生 2026-12-14）：输入框 → 发送 → 语音 → 附件，
            // 语音键夹在发送和附件中间。与手机端同款 40dp 方形图标按钮，焦点链按这个顺序串。
            ImageButton attach = iconButton(R.drawable.ic_chat_attach, "附件");
            attach.setOnClickListener(v -> pickFile(false));

            ImageButton send = iconButton(R.drawable.ic_chat_send, "发送");
            send.setOnClickListener(v -> send());
            sendBtn = send;

            // 接上蓝牙耳机（蓝牙 SCO / BLE 耳麦）后就可能具备麦克风，
            // 检测不到输入设备时隐藏，但检测本身失败一律按可用处理，绝不因电视没麦克风而崩。
            tvVoiceBtn = iconButton(R.drawable.ic_chat_voice, "语音消息");
            tvVoiceBtn.setOnClickListener(v -> onTvVoiceClick());
            tvVoiceBtn.setVisibility(ChatMic.available() ? View.VISIBLE : View.GONE);

            bottom.addView(send);
            bottom.addView(tvVoiceBtn);
            bottom.addView(attach);
            root.addView(bottom);
            setupTvFocus(channelView, more, manage, setting, list, input, attach, send, tvVoiceBtn);
        } else {
            ImageButton attach = iconButton(R.drawable.ic_chat_attach, "附件");
            attach.setOnClickListener(v -> pickFile(false));
            ImageButton send = iconButton(R.drawable.ic_chat_send, "发送");
            send.setOnClickListener(v -> send());
            sendBtn = send;
            // 手机：输入框 → 附件 → 发送（微信式，拇指顺手）
            bottom.addView(attach);
            bottom.addView(send);
            root.addView(bottom);
        }
        // 恢复最后一次的输入模式：与「最后所在频道」同一套本机记忆，语音/文字都按上次退出时的状态还原。
        // TV 端没有手机那套「语音/文字」切换键，applyVoiceMode() 会强制回落到文字模式，也不会读写这个键。
        voiceMode = !tv && ChatConfig.inputVoiceMode();
        applyVoiceMode();
        applyStyle();
    }

    /** 手机端底栏小图标按钮：与左侧语音切换键同款（40dp 方形、6dp padding、FIT_CENTER） */
    private ImageButton iconButton(int resId, String desc) {
        ImageButton b = new ImageButton(this);
        b.setId(View.generateViewId());
        b.setImageResource(resId);
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);
        b.setPadding(dp(6), dp(6), dp(6), dp(6));
        int sz = dp(40);
        b.setLayoutParams(new LinearLayout.LayoutParams(sz, sz));
        b.setContentDescription(desc);
        styleIcons.add(b);
        return b;
    }

    /**
     * 应用当前交流页风格（跟随系统配色 / 手动三选一），只改颜色、圆角与焦点描边，
     * 控件数量、位置、点击与遥控器焦点链一概不动。风格未变时直接返回，零重绘。
     */
    private void applyStyle() {
        String style = ChatStyle.current();
        if (style.equals(appliedStyle)) return;
        appliedStyle = style;
        boolean tv = Util.isLeanback();
        if (rootView != null) rootView.setBackground(ChatStyle.pageBackground());
        if (channelView != null) {
            channelView.setTextColor(ChatStyle.textPrimary());
            if (tv) channelView.setBackground(ChatStyle.tvChannelFocusDrawable());
        }
        if (input != null) {
            input.setTextColor(ChatStyle.textPrimary());
            input.setHintTextColor(ChatStyle.hintColor());
            input.setPadding(dp(12), dp(8), dp(12), dp(8));
            input.setBackground(tv ? ChatStyle.tvFocusDrawable(true) : ChatStyle.inputBackground(false));
        }
        for (ImageButton b : styleIcons) {
            b.setColorFilter(ChatStyle.iconFg());
            b.setBackground(tv ? ChatStyle.tvFocusDrawable(false) : ChatStyle.iconBackground(false));
        }
        if (adapter != null) adapter.notifyDataSetChanged();
    }

    /**
     * 两端 edge-to-edge：顶栏让开状态栏，底栏让开导航栏 + 输入法（马先生 2026-12-15 起 TV 端也挂）。
     * 键盘弹出时把 IME 高度并入 bottom padding，整个 LinearLayout 被上推，消息列表与输入框始终露在键盘上方；
     * 键盘收起时 bottom 自动回落到导航栏高度。ime() 与 navigationBars() 用 union 取最大，不会双重叠加。
     */
    private void applyInsets(View root, int pad) {
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsetsCompat.Type.ime() | WindowInsetsCompat.Type.navigationBars()).bottom;
            v.setPadding(pad, pad + top, pad, pad + bottom);
            boolean shown = insets.isVisible(WindowInsetsCompat.Type.ime());
            if (shown != imeShown) {
                imeShown = shown;
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "输入法" + (shown ? "弹出" : "收起") + " 底部避让=" + bottom + "px");
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(root);
    }

    /**
     * 仿微信切换：文字输入框 ↔ 按住说话（发送键只在文字模式出现）。
     * 切完立刻把模式写进本机配置，下次进入交流页（含进程被杀后重建）按最后一次的状态恢复，
     * 不再一律回到文字模式 —— 与「最后所在频道」同一套记忆方式，但只记本机、不参与跨设备同步。
     */
    private void toggleVoiceMode() {
        if (voiceBtn == null || switchBtn == null || recorder.isRecording()) return;
        voiceMode = !voiceMode;
        applyVoiceMode();
        ChatConfig.inputVoiceMode(voiceMode);
    }

    /** 把 voiceMode 落到 UI：进入页面恢复与点击切换共用一份显隐逻辑。TV 端没有手机那套切换键，恒为文字模式。 */
    private void applyVoiceMode() {
        if (voiceBtn == null || switchBtn == null || sendBtn == null || input == null) {
            voiceMode = false;
            return;
        }
        input.setVisibility(voiceMode ? View.GONE : View.VISIBLE);
        voiceBtn.setVisibility(voiceMode ? View.VISIBLE : View.GONE);
        sendBtn.setVisibility(voiceMode ? View.GONE : View.VISIBLE);
        // 语音模式显示「键盘」图标（点它切回文字），文字模式显示「语音」图标
        switchBtn.setImageResource(voiceMode ? R.drawable.ic_chat_keyboard : R.drawable.ic_chat_voice);
        switchBtn.setContentDescription(voiceMode ? "切换到键盘" : "切换到语音");
    }

    // 12-16 马先生：去掉「连按两次 OK 发送」（原实现会消费 DPAD_CENTER/ENTER，
    // 导致 TV 端输入框拉不起系统键盘）。确定键现在回归系统默认；发送走底栏「发送」按钮
    // 或菜单键（dispatchKeyEvent），功能不丢。

    /**
     * TV 遥控器：焦点高亮 + 明确的上下左右焦点链，进入页面默认聚焦消息列表。
     *
     * 横向做成一圈闭环（马先生 2026-12-04，测试用户反馈「在输入框得一下拨到最顶上才碰得到设置 / 频道」）：
     *   频道 → 更多 → 管理 → 设置 → 输入框 → 发送 → 附件 →（回到）频道
     * 往右一直按，底栏走到头（附件）直接绕回顶栏最上、顶栏走到头（设置）直接绕回底栏输入框，
     * 不必再穿过中间的消息列表一层层按上；往左也对称闭环，在输入框按一下左就直接到「设置」，
     * 比向右绕一圈还快。上下链（设置 ↓ 列表 ↓ 输入框、输入框/发送/附件 ↑ 列表）原样保留，
     * 翻消息仍走原来的路径。手机端不走这个方法，触摸操作完全不受影响。
     */
    private void setupTvFocus(TextView channel, ImageButton more, ImageButton manage, ImageButton setting, RecyclerView recycler, EditText edit, View attach, View send, View voice) {
        View[] items = {channel, more, manage, setting, edit, attach, send, voice};
        for (View v : items) {
            v.setFocusable(true);
            v.setFocusableInTouchMode(true);
            v.setBackgroundResource(R.drawable.selector_chat_focus);
            if (v instanceof TextView && v != edit) ((TextView) v).setTextSize(18);
        }
        // 顶栏横向：频道 → 更多 → 管理 → 设置
        channel.setNextFocusRightId(more.getId());
        channel.setNextFocusLeftId(attach.getId());   // 顶栏最左再往左：绕回底栏最右（附件），闭环
        more.setNextFocusLeftId(channel.getId());
        more.setNextFocusRightId(manage.getId());
        manage.setNextFocusLeftId(more.getId());
        manage.setNextFocusRightId(setting.getId());
        setting.setNextFocusLeftId(manage.getId());
        setting.setNextFocusRightId(edit.getId());    // 顶栏最右再往右：绕回底栏输入框，闭环
        setting.setNextFocusDownId(recycler.getId());
        // 底栏横向（输入框 → 发送 → 语音 → 附件，输入完右一下即发送）
        edit.setNextFocusLeftId(setting.getId());     // 底栏最左再往左：一下就到顶栏「设置」
        edit.setNextFocusRightId(send.getId());
        send.setNextFocusLeftId(edit.getId());
        send.setNextFocusRightId(voice.getId());
        voice.setNextFocusLeftId(send.getId());
        voice.setNextFocusRightId(attach.getId());
        attach.setNextFocusLeftId(voice.getId());
        attach.setNextFocusRightId(channel.getId());  // 底栏最右再往右：绕回顶栏「频道」，闭环
        // 消息列表与上下栏互通
        recycler.setFocusable(true);
        recycler.setNextFocusUpId(setting.getId());
        recycler.setNextFocusDownId(edit.getId());
        edit.setNextFocusUpId(recycler.getId());
        attach.setNextFocusUpId(recycler.getId());
        send.setNextFocusUpId(recycler.getId());
        voice.setNextFocusUpId(recycler.getId());
        // 默认焦点落在消息列表，遥控器上下即可翻看消息
        recycler.post(recycler::requestFocus);
    }

    /** TV 聚焦任务用单个稳定 Runnable：可随时 removeCallbacks 撤销，连播换条不会叠加抢焦点 */
    private int focusTargetPos = -1;
    private int focusRetry;
    private final Runnable focusTask = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed() || adapter == null || focusTargetPos < 0) return;
            // 只认「这一条还在播」：播完 / 被顶掉就不再抢焦点
            ChatMessage m = focusTargetPos < adapter.items().size() ? adapter.items().get(focusTargetPos) : null;
            if (m == null || !com.fongmi.android.tv.chat.ChatVoicePlayer.get().isPlaying(m)) return;
            RecyclerView.ViewHolder vh = list.findViewHolderForAdapterPosition(focusTargetPos);
            if (vh != null && vh.itemView != null) {
                View focused = getCurrentFocus();
                View f = list.findFocus();
                boolean inBar = focused != null && focused != list && f == null;
                if (!inBar && (f == null || f == vh.itemView)) vh.itemView.requestFocus();
                return;
            }
            if (focusRetry++ < 8) com.fongmi.android.tv.App.post(this, 100);
        }
    };

    /**
     * 把当前正在播的那条语音滚进视野；TV 端再把遥控器焦点落到它身上（马先生 2026-12-15：
     * TV 版没自动聚焦当前播放语音）。smoothScrollToPosition 只保证滚到可见，不会给 item 焦点。
     */
    private void revealPlaying(int pos) {
        com.fongmi.android.tv.App.removeCallbacks(focusTask); // 撤掉上一条还没跑完的聚焦链
        list.smoothScrollToPosition(pos);
        if (!com.fongmi.android.tv.utils.Util.isLeanback()) return;
        focusTargetPos = pos;
        focusRetry = 0;
        com.fongmi.android.tv.App.post(focusTask, 100);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** 频道号下拉：列出已加入频道，点选即切换；管理/新建入口单独放管理里 */
    private void switchChannel() {
        String[] chs = ChatConfig.channels();
        if (chs.length == 0) {
            new AlertDialog.Builder(this)
                    .setTitle("还没有频道")
                    .setMessage("请先到「管理 → 添加频道」加入一个频道。")
                    .setPositiveButton("打开管理", (d, w) -> manageChannels())
                    .setNegativeButton("取消", null)
                    .show();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("切换频道")
                .setItems(chs, (d, which) -> {
                    String name = chs[which];
                    if (name.equals(channel)) return;
                    joinChannel(name);
                })
                .setPositiveButton("管理频道", (d, w) -> manageChannels())
                .setNegativeButton("取消", null)
                .show();
    }

    /** 切到指定频道：更新当前频道、补 join、清空列表并重拉历史 */
    private void joinChannel(String name) {
        channel = name;
        ChatConfig.channel(name);
        // 主动切到这个频道 = 已查看，锁屏页上的该频道红点 / 自动切频道信号同步清掉
        ChatLockSignal.markRead(name);
        ChatClient.get().join(name);
        channelView.setText(name + " ▾");
        adapter.set(new ArrayList<ChatMessage>());
        loadHistory();
        Toast.makeText(this, "已切换到：" + name, Toast.LENGTH_SHORT).show();
    }

    /** 加入新频道（仅从「管理 → 添加频道」进入，避免点频道号就弹新建） */
    private void chooseChannel() {
        android.widget.EditText edit = new android.widget.EditText(this);
        edit.setHint("输入频道名（" + ChatCrypto.channelHint() + "）");
        new AlertDialog.Builder(this)
                .setTitle("加入频道")
                .setView(edit)
                .setPositiveButton("加入", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    String err = ChatCrypto.channelRuleError(name);
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
                        return;
                    }
                    joinChannel(name);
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
        // 最后一项保留原来的「添加频道」入口：三个按钮位让给两个清理功能后，不能把加频道弄丢
        CharSequence[] items = new CharSequence[chs.length + 1];
        System.arraycopy(chs, 0, items, 0, chs.length);
        items[chs.length] = "＋ 添加频道";
        new AlertDialog.Builder(this)
                .setTitle("频道管理")
                .setItems(items, (d, which) -> {
                    if (which == chs.length) chooseChannel();
                    else channelActions(chs[which]);
                })
                .setPositiveButton("全部清理", (d, w) -> confirmClearCache())
                .setNeutralButton("按频道清理记录及附件", (d, w) -> chooseChannelToClear(chs))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 与「交流设置 → 频道管理」保持同一套动作：单独清理 / 仅退出 / 退出并删记录 */
    private void channelActions(String name) {
        String[] actions = {"清理本频道记录及附件", "仅退出频道", "退出并删除本地记录"};
        new AlertDialog.Builder(this)
                .setTitle("频道：" + name)
                .setItems(actions, (d, which) -> {
                    if (which == 0) confirmClearChannel(name);
                    else if (which == 1) quit(name, false);
                    else quit(name, true);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void chooseChannelToClear(String[] chs) {
        new AlertDialog.Builder(this)
                .setTitle("按频道清理记录及附件")
                .setMessage("选择要清理的频道。只清该频道在本机的记录与附件，不退出频道，其它频道和设置不受影响。")
                .setItems(chs, (d, which) -> confirmClearChannel(chs[which]))
                .setNegativeButton("取消", null)
                .show();
    }

    private void confirmClearChannel(String name) {
        new AlertDialog.Builder(this)
                .setTitle("清理频道：" + name)
                .setMessage("将清空频道「" + name + "」在本机的对话记录和语音 / 图片 / 附件缓存。\n\n不会退出频道，其它频道的记录与附件、服务器地址、昵称、各项开关和同步设置都保留，服务端与其它设备上的消息不受影响。\n\n本机清掉的记录无法恢复；服务端仍在暂存期内的消息，下次进入该频道或重连时会自动补回。")
                .setPositiveButton("确认清理", (d, w) -> doClearChannel(name))
                .setNegativeButton("取消", null)
                .show();
    }

    private void doClearChannel(String name) {
        new Thread(() -> {
            int n = ChatManager.get().clearChannel(name);
            runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                    "频道 " + name + " 已清理，删除 " + n + " 个附件文件", Toast.LENGTH_SHORT).show());
        }, "chat-clear-channel").start();
    }

    private void confirmClearCache() {
        new AlertDialog.Builder(this)
                .setTitle("全部清理")
                .setMessage("将清空全部频道在本机的对话记录、语音 / 图片 / 附件缓存，以及首页未读角标。\n\n服务器地址、昵称、已加入频道、各项开关和同步设置都会保留，服务端与其它设备上的消息不受影响。\n\n本机清掉的记录无法恢复；服务端仍在暂存期内的消息，下次进入交流页或重连时会自动补回。")
                .setPositiveButton("确认全部清理", (d, w) -> doClearCache())
                .setNegativeButton("取消", null)
                .show();
    }

    private void doClearCache() {
        new Thread(() -> {
            int n = ChatManager.get().clearCache();
            runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                    "已全部清理，删除 " + n + " 个缓存文件", Toast.LENGTH_SHORT).show());
        }, "chat-clear-cache").start();
    }

    private void quit(String name, boolean delete) {
        ChatClient.get().leave(name);
        // 删本地记录时把该频道的附件一起清掉，避免留下永远没人引用的孤儿文件
        if (delete) ChatManager.get().clearChannel(name, false);
        if (name.equals(channel)) {
            channel = "";
            channelView.setText("未选择频道 ▾");
            adapter.set(new ArrayList<ChatMessage>());
        }
    }

    /**
     * 加载历史：先从本地聊天库取最近一页立即渲染，再向服务端补拉最新一页。
     * 以前只认网络回包，断线 / 重连 / 服务端只保留一天时，列表会被打回旧的一页甚至空掉；
     * 本地首屏让内容只增不减，网络回来的是增量合并，不会再出现「对话内容回滚」。
     */
    private void loadHistory() {
        if (TextUtils.isEmpty(channel)) return;
        final String target = channel;
        reloadLocalOnly();
        before = 0;
        ChatClient.get().pull(target, 0);
    }

    /**
     * 只读本机聊天库重绘首屏，不向服务端发 pull。
     * 用于页面被系统回收重建、历史回包早于 EventBus 注册、或服务端这一页为空时兜底：
     * 宁可先让用户看到本机记录，也不能让列表一直空着。adapter.merge 按 id 去重，重复调无害。
     */
    private void reloadLocalOnly() {
        if (TextUtils.isEmpty(channel)) return;
        final String target = channel;
        final String room = ChatCrypto.room(target);
        new Thread(() -> {
            final List<ChatMessage> local;
            try {
                local = new ArrayList<>(ChatDatabase.get().dao().latest(room, 40));
            } catch (Throwable t) {
                return;
            }
            Collections.reverse(local); // 库里按时间倒序，列表统一按时间升序（旧→新）
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || !target.equals(channel)) return;
                boolean atBottom = isAtBottom();
                if (adapter.merge(local) > 0 && atBottom) scrollToBottom();
            });
        }, "chat-local-load").start();
    }

    private void send() {
        String text = input.getText().toString();
        if (TextUtils.isEmpty(text)) return;
        if (TextUtils.isEmpty(channel)) {
            Toast.makeText(this, "请先加入频道", Toast.LENGTH_SHORT).show();
            return;
        }
        ChatManager.SendResult r = ChatManager.get().sendText(channel, text);
        // 断线 / 投递失败时保留草稿并明确提示，不能像旧版那样无条件清空输入框假装发成功了
        if (r.ok) {
            input.setText("");
            // 发完光标默认回到文本输入框（马先生 2026-12-15）：点发送按钮会把焦点带走，
            // 不补回来的话接着打字就得再按一下遥控器 / 点一下输入框，不科学。
            // 只 requestFocus，不主动弹软键盘，交给系统按当前输入法状态处理。
            input.requestFocus();
        } else Toast.makeText(this, failMessage("消息", r), Toast.LENGTH_LONG).show();
    }

    // ---------- TV 点击式语音（点一下开始录、再点一下停止发送） ----------

    /**
     * TV 遥控器没有「按住说话」：改成点击切换。点一下开录，再点一下停止并发送。
     * 电视常年没内置麦克风，但接蓝牙耳机（SCO / BLE 耳麦）、USB 麦克风后能录；
     * 每次点都重新查一次输入设备（蓝牙随时可能连上/断开），没有就给一句人话提示，
     * 录音启动失败由 ChatRecorder 内部 catch 兜底返回 false，绝不因电视不支持麦克风而崩。
     */
    private void onTvVoiceClick() {
        if (recorder.isRecording()) {
            Toast.makeText(this, "正在结束并发送语音…", Toast.LENGTH_SHORT).show();
            finishRecord(false);
            updateTvVoiceBtn(false);
            return;
        }
        if (TextUtils.isEmpty(channel)) {
            Toast.makeText(this, "请先加入频道", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!ChatMic.available()) {
            String tip = ChatMic.hasBluetoothMic()
                    ? "已检测到蓝牙麦克风，请稍候再试" : "这台设备没有可用的麦克风，接上蓝牙耳机或麦克风后可发语音";
            Toast.makeText(this, tip, Toast.LENGTH_SHORT).show();
            return;
        }
        if (!hasRecordPermission()) {
            requestRecord();
            return;
        }
        // 只在「准备开录」这一刻拦；上面 recorder.isRecording() 的停止分支已先行返回，
        // 不会被误挡（正在播放语音时点第二下仍要能停止并发送）
        if (com.fongmi.android.tv.chat.ChatVoicePlayer.get().isBusy()) {
            rejectRecord(tvVoiceBtn);
            return;
        }
        cancelRecord = false;
        if (recorder.start(this)) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "TV 语音：点击开录成功");
            updateTvVoiceBtn(true);
            showRecordOverlay(); // 录音中：麦克风 + 音量条 + 计时 + 「再点一下发送」
        } else {
            // MediaRecorder 起不来（蓝牙 SCO 没建链、别的 App 占着麦克风等）：只提示，不崩
            Toast.makeText(this, "无法启动录音，请确认蓝牙耳机已连接或关闭其它录音应用", Toast.LENGTH_SHORT).show();
            updateTvVoiceBtn(false);
        }
    }

    /** 录音中把图标换成「停止」含义（叠加选中态），结束时还原；TV 不显示手机那套浮层 */
    private void updateTvVoiceBtn(boolean recording) {
        if (tvVoiceBtn == null) return;
        tvVoiceBtn.setSelected(recording); // 选中态由 selector_chat_focus 高亮，麦克风图标不变
        tvVoiceBtn.setContentDescription(recording ? "停止并发送语音" : "语音消息");
    }

    // ---------- 按住说话 ----------

    /**
     * 正在播放语音消息时点录音按钮：**闪红返回**（马先生 2026-12-15，模仿手机对讲机）。
     * 不进入录音、不弹权限，按钮闪一下红再恢复，明确告诉用户这会儿不能说话，避免声音串。
     */
    private void rejectRecord(View v) {
        Toast.makeText(this, "正在播放语音，暂不能录音", Toast.LENGTH_SHORT).show();
        if (v == null) return;
        // 只闪 alpha，不动背景 drawable（TV 按钮的 selector 焦点高亮要保持有效）
        v.animate().alpha(0.3f).setDuration(90).withEndAction(() -> v.animate().alpha(1f).setDuration(90).start()).start();
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音被拦：正在播放语音消息");
    }

    private boolean onVoiceTouch(View v, MotionEvent event) {
        // 只在「准备开始录音」这一刻拦：录音已经开始后若来了新语音自动播放（isBusy 变 true），
        // 松手 ACTION_UP / 上滑 ACTION_MOVE 绝不能被吞掉，否则停不下来、只能等 60 秒自动发出去。
        if (event.getAction() == MotionEvent.ACTION_DOWN && !recorder.isRecording()
                && com.fongmi.android.tv.chat.ChatVoicePlayer.get().isBusy()) {
            rejectRecord(v);
            return true;
        }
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
                if (recorder.isRecording()) {
                    boolean over = downY - event.getY() > dp(60);
                    if (over != cancelRecord) {
                        cancelRecord = over;
                        updateRecordCancel(over);
                        com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音浮层：上滑取消=" + over);
                    }
                }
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
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音：缺 RECORD_AUDIO 权限，申请中");
            requestRecord();
            return;
        }
        if (recorder.start(this)) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音：MediaRecorder 启动成功");
            if (voiceBtn != null) voiceBtn.setText("松开发送 · 上滑取消");
            showRecordOverlay();
        } else {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音：MediaRecorder 启动失败");
            Toast.makeText(this, "无法启动录音", Toast.LENGTH_SHORT).show();
        }
    }

    private void finishRecord(boolean cancel) {
        finishRecord(cancel, false);
    }

    /**
     * 结束一次录音。auto=true 表示是录满 60 秒自动结束（用户手指还按在按钮上），
     * 此时必须沿用 cancelRecord：用户已经上滑到取消区就不能再发出去。
     */
    private void finishRecord(boolean cancel, boolean auto) {
        if (!recorder.isRecording()) return;
        hideRecordOverlay();
        File file = recorder.getOutput();
        int seconds = recorder.stop(); // stop() 会把文件所有权移交给这里，onDestroy 不会再删它
        resetVoiceBtn();
        updateTvVoiceBtn(false); // TV 点击式录音收尾（含 60 秒自动结束）时还原图标选中态
        if (cancel || seconds <= 0) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音：放弃发送 cancel=" + cancel + " 秒数=" + seconds + " auto=" + auto);
            if (file != null && file.exists()) file.delete();
            // 旧版「录得太短」静默丢弃、什么都不提示，用户会以为已经发出去了。
            if (cancel) Toast.makeText(this, auto ? "录音已达 60 秒，已取消" : "已取消", Toast.LENGTH_SHORT).show();
            else Toast.makeText(this, auto ? "录音未完成，请重试" : "说话时间太短，请按住再久一点", Toast.LENGTH_SHORT).show();
            return;
        }
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音：结束 秒数=" + seconds + " 文件=" + (file == null ? "null" : file.length() + "B") + " auto=" + auto);
        // 上传是同步 HTTP，必须放后台线程：在主线程执行会被系统抛 NetworkOnMainThreadException，
        // 旧版因此语音/图片/附件全部发送失败，且被吞成「可能超过限额」。结果回主线程弹提示。
        final File voiceFile = file;
        final int voiceSeconds = seconds;
        final String voiceChannel = channel;
        new Thread(() -> {
            ChatManager.SendResult r = ChatManager.get().sendVoiceFile(voiceChannel, voiceFile, voiceSeconds);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音发送结果 ok=" + r.ok + " code=" + r.code + " 秒数=" + voiceSeconds);
            // 原始录音是明文，上传/缓存用的是加密后的另一份文件；发完即删，不在磁盘上留明文语音。
            if (voiceFile != null && voiceFile.exists()) voiceFile.delete();
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return; // 发完就退出页面时别在已销毁的 Activity 上弹 Toast
                if (r.ok) {
                    // 成功提示只在调试模式显示：正常使用时列表里多出的语音气泡本身就是反馈，
                    // 不必再弹「已发送语音 X 秒」打扰（马先生 2026-12-02）。失败提示始终保留。
                    // 但「录满 60 秒自动发送」用户没主动松手，必须明确告知已经发出。
                    if (auto) Toast.makeText(this, "录音已达 60 秒，已发送", Toast.LENGTH_SHORT).show();
                    else if (com.fongmi.android.tv.utils.DebugLog.isEnabled())
                        Toast.makeText(this, "已发送语音 " + voiceSeconds + " 秒", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, failMessage("语音", r), Toast.LENGTH_LONG).show();
                }
            });
        }, "chat-voice-send").start();
    }

    /** 按本次发送返回的结果给出准确失败原因，不再读全局 lastResult（并发发送会串台） */
    private String failMessage(String what, ChatManager.SendResult r) {
        if (r == null) return what + "发送失败，请检查交流服务器连接后重试";
        if ("OFFLINE".equals(r.code)) return "交流服务器未连接，" + what + "未发送，请检查网络后重试";
        if ("TOO_LARGE".equals(r.code)) {
            return what + "超过服务端限额" + (r.limit > 0 ? "（上限 " + (r.limit / 1024 / 1024) + " MB）" : "") + "，请缩小后重发";
        }
        if ("MAGIC_MISMATCH".equals(r.code)) return what + "格式未通过服务端校验，请换个文件重试";
        if ("RATE_LIMIT".equals(r.code)) return "发送太频繁，请稍后再试";
        if ("EXCEPTION".equals(r.code)) return what + "发送异常，请检查网络后重试";
        return what + "发送失败，请检查交流服务器连接后重试";
    }

    private void resetVoiceBtn() {
        if (voiceBtn != null) voiceBtn.setText("按住说话");
    }

    /** 微信式录音浮层：居中圆角卡片，麦克风 + 音量条 + 计时 + 上滑取消提示。默认隐藏，不拦截触摸 */
    private void buildRecordOverlay() {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#E62B2B2B"));
        bg.setCornerRadius(dp(16));

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(30), dp(22), dp(30), dp(20));
        card.setBackground(bg);
        card.setMinimumWidth(dp(196));
        card.setClickable(false);
        card.setFocusable(false);

        // 红色圆形底 + 白色话筒
        GradientDrawable micBg = new GradientDrawable();
        micBg.setShape(GradientDrawable.OVAL);
        micBg.setColor(Color.parseColor("#F04C4C"));
        FrameLayout micBox = new FrameLayout(this);
        micBox.setBackground(micBg);
        ImageView mic = new ImageView(this);
        mic.setImageResource(R.drawable.ic_chat_voice);
        mic.setColorFilter(Color.WHITE);
        mic.setScaleType(ImageView.ScaleType.FIT_CENTER);
        FrameLayout.LayoutParams micLp = new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER);
        micBox.addView(mic, micLp);
        recordMic = micBox;
        LinearLayout.LayoutParams boxLp = new LinearLayout.LayoutParams(dp(54), dp(54));
        boxLp.bottomMargin = dp(14);
        card.addView(micBox, boxLp);

        // 音量条：7 根竖条，随说话幅值点亮/跳动
        recordBars = new LinearLayout(this);
        recordBars.setOrientation(LinearLayout.HORIZONTAL);
        recordBars.setGravity(Gravity.CENTER_VERTICAL);
        for (int i = 0; i < 7; i++) {
            View bar = new View(this);
            GradientDrawable bd = new GradientDrawable();
            bd.setColor(Color.WHITE);
            bd.setCornerRadius(dp(2));
            bar.setBackground(bd);
            bar.setAlpha(0.25f);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(4), dp(26));
            lp.setMargins(dp(3), 0, dp(3), 0);
            recordBars.addView(bar, lp);
        }
        LinearLayout.LayoutParams barsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(26));
        barsLp.bottomMargin = dp(12);
        card.addView(recordBars, barsLp);

        recordTime = new TextView(this);
        recordTime.setText("00:00");
        recordTime.setTextColor(Color.WHITE);
        recordTime.setTextSize(18);
        card.addView(recordTime);

        recordTip = new TextView(this);
        // TV 是「点一下开录、再点一下停发」，没有上滑取消；提示文案按端给准
        recordTip.setText(Util.isLeanback() ? "录音中 · 再点一下发送" : "松开发送 · 上滑取消");
        recordTip.setTextColor(Color.parseColor("#D8D8D8"));
        recordTip.setTextSize(13);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tipLp.topMargin = dp(8);
        card.addView(recordTip, tipLp);

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        addContentView(card, lp);
        card.setVisibility(View.GONE);
        recordOverlay = card;
    }

    /** 开始录音：显示浮层并启动计时/音量刷新 */
    private void showRecordOverlay() {
        if (recordOverlay == null) return;
        updateRecordCancel(false);
        recordTime.setText("00:00");
        recordOverlay.setVisibility(View.VISIBLE);
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音浮层：显示");
        if (!recordTicking) {
            recordTicking = true;
            recordHandler.post(recordTick);
        }
    }

    /** 结束录音（发送或取消）：隐藏浮层并停掉刷新 */
    private void hideRecordOverlay() {
        recordHandler.removeCallbacks(recordTick);
        recordTicking = false;
        if (recordOverlay != null) recordOverlay.setVisibility(View.GONE);
    }

    /** 上滑到取消区：卡片变红、提示改为「松开取消」；滑回来恢复 */
    private void updateRecordCancel(boolean cancel) {
        if (recordOverlay == null) return;
        GradientDrawable bg = (GradientDrawable) recordOverlay.getBackground();
        bg.setColor(Color.parseColor(cancel ? "#E6433636" : "#E62B2B2B"));
        GradientDrawable micBg = (GradientDrawable) recordMic.getBackground();
        micBg.setColor(Color.parseColor(cancel ? "#9A9A9A" : "#F04C4C"));
        recordTip.setText(cancel ? "松开取消"
                : (Util.isLeanback() ? "录音中 · 再点一下发送" : "松开发送 · 上滑取消"));
        recordTip.setTextColor(cancel ? Color.WHITE : Color.parseColor("#D8D8D8"));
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

    /**
     * 语音点击：微信式连播。点其他人发的语音 → 从这条起按列表顺序自动向下续播后面其他人发的语音；
     * 再点正在播的这条 → 停止；点自己发的语音 → 只单条播放，不参与连播。
     * 归属判断与列表左右分栏用同一套（ChatAdapter.isMine），历史拉回的自己消息也能正确排除。
     */
    private void playVoice(ChatMessage m) {
        if (ChatVoicePlayer.get().isPlaying(m)) {
            ChatVoicePlayer.get().stop();
            return;
        }
        if (adapter == null) return;
        if (ChatAdapter.isMine(m, m.getPlain())) {
            ChatVoicePlayer.get().play(m);
            return;
        }
        List<ChatMessage> all = adapter.items();
        int start = -1;
        for (int i = 0; i < all.size(); i++) {
            ChatMessage x = all.get(i);
            if (x == m || (m.id != null && m.id.equals(x.id))) {
                start = i;
                break;
            }
        }
        if (start < 0) {
            ChatVoicePlayer.get().play(m);
            return;
        }
        // 队列是当前列表的快照：往下只收「其他人发的语音」，文字/图片/附件与自己的语音都跳过
        List<ChatMessage> queue = new ArrayList<>();
        for (int i = start; i < all.size() && queue.size() < 100; i++) {
            ChatMessage x = all.get(i);
            if (x == null || !"voice".equals(x.kind)) continue;
            if (ChatAdapter.isMine(x, x.getPlain())) continue;
            if (TextUtils.isEmpty(x.fileId) || TextUtils.isEmpty(x.channel)) continue;
            queue.add(x);
        }
        if (queue.isEmpty()) ChatVoicePlayer.get().play(m);
        else ChatVoicePlayer.get().playChain(queue);
    }

    private void pickFile(boolean voice) {
        int req = voice ? REQ_FILE + 1 : REQ_FILE;
        // 个别电视/盒子没有系统文件管理器（GET_CONTENT 无人处理），以前只弹一句提示就没了。
        // 马先生 2026-12-15：这类设备改用 APP 内置的 FileActivity 选文件（两端 manifest 都已注册，
        // 它 setResult 返回 file:// Uri，与 onActivityResult 里 sendFile/sendVoice 的接口完全兼容）。
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        if (voice) i.setType("audio/*");
        boolean nativePicker = i.resolveActivity(getPackageManager()) != null;
        try {
            if (com.fongmi.android.tv.utils.Util.isLeanback() || !nativePicker) {
                startActivityForResult(new Intent(this, com.fongmi.android.tv.ui.activity.FileActivity.class), req);
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "选文件：走内置文件选择器");
            } else {
                startActivityForResult(i, req);
            }
        } catch (Exception e) {
            Toast.makeText(this, "无法打开文件选择器", Toast.LENGTH_SHORT).show();
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "选文件失败：" + e);
        }
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        boolean voice = req == REQ_FILE + 1;
        // 同上：附件上传含同步 HTTP，放后台线程，结果回主线程弹提示
        final String fileChannel = channel;
        final String what = voice ? "语音" : "附件";
        new Thread(() -> {
            ChatManager.SendResult r = voice ? ChatManager.get().sendVoice(fileChannel, uri) : ChatManager.get().sendFile(fileChannel, uri, "file", null);
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (r.ok) {
                    // 同录音直发：成功提示仅在调试模式显示，失败提示始终保留
                    if (com.fongmi.android.tv.utils.DebugLog.isEnabled())
                        Toast.makeText(this, "已发送", Toast.LENGTH_SHORT).show();
                } else {
                    Toast.makeText(this, failMessage(what, r), Toast.LENGTH_LONG).show();
                }
            });
        }, "chat-file-send").start();
    }

    private void onShareClick(ChatMessage m) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(m.getPlain());
            String title = j.optString("title");
            if (!TextUtils.isEmpty(title)) SearchActivity.start(this, title);
        } catch (Exception ignored) {
        }
    }

    /** 是不是登录态附件：kind 必须留在服务端白名单里，靠 payload 的 cookie 标记认 */
    private boolean isCookieShare(ChatMessage m) {
        try {
            return new org.json.JSONObject(m.getPlain()).optInt(com.fongmi.android.tv.share.CookieShare.FLAG, 0) == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 网盘登录状态附件（马先生 2026-12-18）：下载密文 → 解密 → 直接覆盖本机登录态。
     * 不弹风险确认、不合并；频道是用户自己选的，点这张卡片就是明确的导入动作。
     */
    private void onCookieClick(ChatMessage m) {
        Toast.makeText(this, "正在接收登录状态…", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            File f = ChatLimits.file(m.fileId);
            if (!f.exists() && !ChatClient.get().download(m.channel, m.fileId, f)) {
                runOnUiThread(() -> Toast.makeText(this, "登录状态附件下载失败或已过期", Toast.LENGTH_SHORT).show());
                return;
            }
            try {
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                java.io.FileInputStream fis = new java.io.FileInputStream(f);
                byte[] buf = new byte[8192];
                int k;
                while ((k = fis.read(buf)) != -1) bos.write(buf, 0, k);
                fis.close();
                byte[] plain = ChatCrypto.decryptBytes(m.channel, bos.toByteArray());
                com.fongmi.android.tv.share.CookieShare.overwrite(plain);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, "网盘登录状态已覆盖本机", Toast.LENGTH_SHORT).show();
                    try {
                        ChatClient.get().checkSettings();
                    } catch (Throwable ignored) {
                    }
                });
            } catch (Exception e) {
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "登录状态导入失败：" + e);
                runOnUiThread(() -> Toast.makeText(this, "登录状态导入失败", Toast.LENGTH_SHORT).show());
            }
        }, "chat-cookie-import").start();
    }

    /** 交流频道里的设置分享卡片：先解密校验，再走风险确认 → 合并/覆盖 → 去重导入 */
    private void onSettingClick(ChatMessage m) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(m.getPlain());
            String code = j.optString("code");
            if (TextUtils.isEmpty(code)) return;
            com.fongmi.android.tv.share.ShareImport.request(this, code);
        } catch (Exception ignored) {
        }
    }

    private void onFileClick(ChatMessage m) {
        if (TextUtils.isEmpty(m.fileId)) return;
        if ("voice".equals(m.kind)) {
            playVoice(m);
            return;
        }
        if (isCookieShare(m)) {
            onCookieClick(m);
            return;
        }
        // 图片 / 视频走内置查看器，不再 ACTION_VIEW 调系统播放器（马先生 2026-12-02）
        String name = m.fileName == null ? "" : m.fileName;
        if (ChatMedia.isMedia(name)) {
            ChatMedia.clearFailed(m.fileId); // 主动点开允许重新下载
            final boolean video = ChatMedia.isVideo(name);
            if (!ChatMedia.plainFile(this, m).exists())
                Toast.makeText(this, "正在下载附件…", Toast.LENGTH_SHORT).show();
            new Thread(() -> {
                File plain = ChatMedia.prepare(getApplicationContext(), m);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    if (plain == null) {
                        Toast.makeText(this, "附件下载失败或已过期", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    ChatMediaActivity.start(this, plain, video, name);
                });
            }, "chat-media-open").start();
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
            // 按真实 MIME 发出去后，TV 上可能压根没有能接的应用，先查再跳，避免抛异常
            if (i.resolveActivity(getPackageManager()) == null) {
                Toast.makeText(this, "当前设备没有可打开该附件的应用", Toast.LENGTH_SHORT).show();
                return;
            }
            startActivity(i);
        } catch (Exception e) {
            Toast.makeText(this, "打开失败", Toast.LENGTH_SHORT).show();
        }
    }

    /**
     * 非媒体附件走系统打开时的 MIME。以前一律返回通配类型（星号斜杠星号），
     * TV 上会被自家播放页（ACTION_VIEW + content/file）接走，拿 ExoPlayer 去播一张
     * .jpg 导致 native 崩（2026-12-02 Sony KD-65X80L 14:48 那份 crash 日志）。
     * 这里按真实后缀给类型，认不出的给 application/octet-stream，不再用通配把文件丢给播放器。
     */
    private String mimeOf(String name) {
        String n = name == null ? "" : name;
        String ext = n.lastIndexOf('.') >= 0 ? n.substring(n.lastIndexOf('.') + 1).toLowerCase() : "";
        if ("apk".equals(ext)) return "application/vnd.android.package-archive";
        if ("mp4".equals(ext) || "mkv".equals(ext) || "webm".equals(ext)) return "video/mp4";
        if ("mp3".equals(ext) || "m4a".equals(ext) || "aac".equals(ext) || "ogg".equals(ext)) return "audio/*";
        String mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
        return TextUtils.isEmpty(mime) ? "application/octet-stream" : mime;
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onChat(ChatEvent e) {
        // 12-16：服务端昵称黑名单命中会回 t=error / code=NICK_FORBIDDEN，
        // 之前 ChatActivity 没订阅 ERROR，用户看不到「发送无效」的提示，这里补上。
        if (e.getType() == ChatEvent.Type.ERROR) {
            String s = e.getMsg();
            if (TextUtils.isEmpty(s)) s = e.getCode();
            if (!TextUtils.isEmpty(s)) Toast.makeText(this, s, Toast.LENGTH_LONG).show();
            return;
        }
        if (e.getType() == ChatEvent.Type.HISTORY) {
            // 只认当前频道：重连补拉会给所有已加入频道各发一次 pull，别的频道历史混进来
            // 会把当前列表整表替换成「旧的一页」，正是内容回滚的最大来源。
            if (TextUtils.isEmpty(channel) || !ChatCrypto.room(channel).equals(e.getRoom())) return;
            List<ChatMessage> items = e.getItems();
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "历史合并 条数="
                    + (items == null ? 0 : items.size()) + " sync=" + e.isSync()
                    + " before=" + e.getBefore() + " 当前游标=" + before);
            if (items == null || items.isEmpty()) {
                // 服务端这一页是空的（例如数据卷被重置）：绝不清空列表。若眼前也是一片空白，
                // 用本机记录兜底重绘一次，别让用户看到「发完了却什么都没有」。
                if (!localRedrawDone && e.getBefore() <= 0 && adapter != null
                        && adapter.getItemCount() == 0 && !TextUtils.isEmpty(channel)) {
                    localRedrawDone = true;
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "历史回包为空且列表为空，本机记录重绘首屏");
                    reloadLocalOnly();
                }
                return;
            }
            long reqBefore = e.getBefore();
            // 首屏 / 后台补拉：有序合并（只增不减）；分页拉更早的一批：合并后保持滚动锚点
            mergeKeepingAnchor(items, !e.isSync() && reqBefore == 0);
            // 分页游标由「首屏或明确翻页请求」推进；补拉 / 无法配对的过期回包不动游标。
            // 注意：WS 刚连上时 refreshAll 的补拉也是 before=0，得让它把游标初始化出来，
            // 否则用户点「更多」时 before 还是 0，会重复拉第一页而不是更早的一页。
            if (reqBefore >= 0 && (!e.isSync() || before == 0)) {
                long min = Long.MAX_VALUE;
                for (ChatMessage m : items) if (m.seq > 0) min = Math.min(min, m.seq);
                if (min != Long.MAX_VALUE) before = min;
            }
        } else if (e.getType() == ChatEvent.Type.ACK) {
            // 本地占位消息拿到服务端 seq/ts 后原位对齐，避免盒子时钟不准造成顺序倒挂
            if (e.getSeq() > 0) adapter.bindSeq(e.getId(), e.getSeq(), e.getTs());
        } else if (e.getType() == ChatEvent.Type.REMOVE) {
            // 发送帧投递失败：撤掉刚插进来的本地占位气泡，不留一条谁都收不到的幽灵消息
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "列表撤回占位 id=" + e.getId());
            if (adapter != null) adapter.remove(e.getId());
        } else if (e.getType() == ChatEvent.Type.MESSAGE) {
            ChatMessage m = e.getMessage();
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "列表合并消息 id=" + (m == null ? "" : m.id)
                    + " kind=" + (m == null ? "" : m.kind) + " mine=" + (m != null && m.mine)
                    + " 频道=" + (m == null ? "" : m.channel));
            if (m != null && !TextUtils.isEmpty(m.channel) && m.channel.equals(channel)) {
                // 实时消息也走有序合并：本地自发占位与服务端回包同 id 时只保留一条，
                // 不再无脑追加到列表末尾造成顺序倒挂；不在底部时保持正在看的位置。
                mergeKeepingAnchor(Collections.singletonList(m), false);
            }
        } else if (e.getType() == ChatEvent.Type.CLEARED) {
            // 全部清理（channel 为空）必然影响当前列表；按频道清理只在清的正是当前频道时清屏，
            // 否则用户清的是别的频道，眼前这一页不该跟着消失。
            String clearedCh = e.getChannel();
            if (!TextUtils.isEmpty(clearedCh) && !clearedCh.equals(channel)) return;
            // 不在这里直接 pull（聊天页可能还在后台 / 已销毁），记个标记，等回到前台再重绘并补拉一次。
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "缓存已清除，列表清空 频道="
                    + (TextUtils.isEmpty(clearedCh) ? "全部" : clearedCh));
            if (adapter != null) adapter.set(new ArrayList<ChatMessage>());
            before = 0;
            pendingReload = true;
        } else if (e.getType() == ChatEvent.Type.VOICE_STATE) {
            // 语音播完只重绘这一条气泡：不整表刷新，滚动位置与 TV 遥控器焦点都不动
            if (adapter != null) adapter.refreshVoice(e.getId());
        }
    }

    /** 是否正贴在最新一条附近：不在底部时不要强行把用户拽回底部 */
    private boolean isAtBottom() {
        int last = layoutManager.findLastCompletelyVisibleItemPosition();
        return last == RecyclerView.NO_POSITION || last >= adapter.getItemCount() - 2;
    }

    /**
     * 有序合并一批消息并保持阅读位置：
     * 合并前记住第一个可见项的 id 与偏移，合并后按 id 找回新位置恢复；
     * 只有原本贴底（或明确指定首屏）才滚到最新。任何回包都不会清空 / 重建列表。
     */
    private void mergeKeepingAnchor(List<ChatMessage> items, boolean firstPage) {
        boolean wasEmpty = adapter.getItemCount() == 0;
        boolean atBottom = isAtBottom();
        int first = layoutManager.findFirstVisibleItemPosition();
        View anchorView = layoutManager.findViewByPosition(first);
        int offset = anchorView == null ? 0 : anchorView.getTop();
        String anchorId = first >= 0 && first < adapter.getItemCount() ? adapter.items().get(first).id : null;

        int added = adapter.merge(items);
        if (added <= 0) return;
        // 原本空列表时首屏一定要贴底（setStackFromEnd 之外再兜一层）
        if (firstPage || wasEmpty || atBottom) {
            scrollToBottom();
            return;
        }
        if (anchorId == null) return;
        List<ChatMessage> all = adapter.items();
        for (int i = 0; i < all.size(); i++) {
            if (anchorId.equals(all.get(i).id)) {
                layoutManager.scrollToPositionWithOffset(i, offset);
                return;
            }
        }
    }

    private void scrollToBottom() {
        int n = adapter.getItemCount();
        if (n > 0) list.scrollToPosition(n - 1);
    }
}
