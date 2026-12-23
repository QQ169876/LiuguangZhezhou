package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.setting.LowSpec;
import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.PowerManager;
import android.provider.Settings;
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
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.utils.Util;

import java.util.ArrayList;
import java.util.List;

/**
 * 交流设置：与「播放设置」平行的独立页面，手机 / TV 两端共用这一套 UI 与逻辑。
 * APP 整体设置里的「交流设置」和交流窗口右上角的「设置」都指向这里，避免两处各写一份。
 *
 * 双端约定（马先生 2026-12-04）：本页及交流模块的功能性改动一律手机 / TV 通用，
 * 只有「锁屏界面显示」「通知栏媒体卡片」这类仅手机端存在的功能才允许只在手机端分支里改；
 * 即时生效、同步范围、频道规则、提示音、服务器等改动两端都要覆盖到。
 */
public class ChatSettingActivity extends AppCompatActivity {

    private static final int REQ_LOCK_PERM = 2003;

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
    /** 交流页界面风格：四选项按钮，默认跟随系统（暗色→暗色方案、亮色→明亮方案） */
    private Button styleBtn;
    /** 新 UI 分类导航与分组容器：旧 UI 时恒为 null */
    private LinearLayout navBar;
    private LinearLayout cardsHost;
    private final List<LinearLayout> sectionCards = new ArrayList<>();
    private final List<TextView> navItems = new ArrayList<>();
    private View[] cardScrolls;
    private int activeSection;
    /** 新 UI 构建期：addSection 切到的当前分组卡片；buildUI() 的 add* 方法直接往这里加控件 */
    private LinearLayout buildCard;
    private boolean buildingNewUI;
    /** 「滋」间隔提示音音量：0~100，默认 50。选中即落盘并试听，改动即时生效 */
    private Button sepVolBtn;
    private int pendingSepVolume;
    private CheckBox muteFullBox;
    private CheckBox autoVoiceBox;
    private CheckBox noVoiceFullBox;
    private TextView voiceHint;
    private CheckBox voiceAssistBox;
    /** 语音消息播放增益：50~500，默认 120。选中即落盘，本机独有、不参与同步 */
    private Button voiceGainBtn;
    private int pendingVoiceGain;
    private CheckBox badgeBox;
    /** 锁屏界面显示语音键：仅手机端有，TV 端恒为 null，所有读写都要判空 */
    private CheckBox lockBox;
    private TextView lockHint;
    /** 后台常驻服务 / 开机自动启动：两个默认全关的可选能力，同样仅手机端有 */
    private CheckBox lockFgBox;
    private CheckBox lockBootBox;
    private TextView lockModeHint;
    /** 副选项「在锁屏界面显示消息」：依赖上面的主开关，主开关关时置灰；仅手机端有 */
    private CheckBox lockMsgBox;
    /** 锁屏媒体控制卡片：与全屏锁屏页是两条独立路子，开关独立、默认开；仅手机端有 */
    private CheckBox mediaCardBox;
    /** 开关联动时 setChecked 会回调自己的 listener，用标志位防递归 */
    private boolean lockLinking;
    private boolean lockModeLinking;
    /** 按持久化值回刷 UI 期间禁止回写，避免联动把刚读出来的值又按旧界面状态覆盖回去 */
    private boolean refreshing;
    /** buildUI 完成前不许提交（低配模式 onCreate 直接 finish 时字段还是 null） */
    private boolean uiReady;
    private final List<View> focusables = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!LowSpec.chat()) { finish(); return; }
        // 新 UI 与旧 UI 共用同一套控件、listener 与落盘逻辑，只是外层容器不同（马先生 2026-12-23）。
        // 旧 UI 是兼容兜底：切回去后 buildUI 走原来的线性长列表，行为与旧版完全一致。
        setContentView(ChatConfig.newSettingUI() ? buildNewUI() : buildUI());
        applySettingTheme();
    }

    @Override
    public void onConfigurationChanged(android.content.res.Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        applySettingTheme();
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
        // 改动即时落盘，不再有「未保存的勾选」需要保护：常驻通知上的「关闭锁屏语音键」
        // 会直接改配置，回到本页按持久化值纠正整组 UI。回刷期间禁止回写，避免申请权限
        // 弹框回来时把刚读出来的值又按旧界面状态覆盖回去。
        refreshing = true;
        if (lockBox != null) {
            lockLinking = true;
            lockModeLinking = true;
            setCheckedQuiet(lockBox, ChatConfig.lockVoice());
            setCheckedQuiet(lockMsgBox, ChatConfig.showLockMessage());
            setCheckedQuiet(lockFgBox, ChatConfig.lockForeground());
            setCheckedQuiet(lockBootBox, ChatConfig.lockBoot());
            setCheckedQuiet(mediaCardBox, ChatConfig.mediaCard());
            lockLinking = false;
            lockModeLinking = false;
        }
        refreshing = false;
        // 从系统设置页（深色模式 / 通知 / 自启动）返回时刷新按钮上显示的当前选项
        if (styleBtn != null) styleBtn.setText(styleLabel());
        updateLockMode();
        updateLockHint();
    }

    /** TV 遥控器输入完直接按返回、手机输入框还没失焦就退出：兜底提交一次，改动绝不丢 */
    @Override
    protected void onPause() {
        commitServer();
        persistAll();
        super.onPause();
    }

    /**
     * 新 UI（马先生 2026-12-23）：左侧分类导航 + 右侧分组卡片，三套主题配色。
     * 关键：所有控件与 listener 仍由 buildUI() 逐项创建（一行逻辑不改），
     * 这里只把已建好的 View 从线性列表里搬家到对应分组卡片，并按导航切换可见分组。
     * 因此新旧 UI 的功能、即时落盘、TV 焦点链、锁屏联动完全同源，兼容问题可一键切回旧 UI。
     */
    private View buildNewUI() {
        boolean tv = Util.isLeanback();
        int pad = dp(tv ? 24 : 16);
        ChatStyle.SettingTheme th = ChatStyle.settingTheme();
        LinearLayout outer = new LinearLayout(this);
        outer.setOrientation(LinearLayout.HORIZONTAL);
        outer.setBackgroundColor(th.board);
        outer.setLayoutParams(new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        // 左侧分类导航
        navBar = new LinearLayout(this);
        navBar.setOrientation(LinearLayout.VERTICAL);
        navBar.setBackgroundColor(th.nav);
        navBar.setPadding(dp(12), pad, dp(12), pad);
        navBar.setLayoutParams(new LinearLayout.LayoutParams(dp(tv ? 200 : 150), ViewGroup.LayoutParams.MATCH_PARENT));
        TextView navTitle = new TextView(this);
        navTitle.setText("交流设置");
        navTitle.setTextColor(th.pri);
        navTitle.setTextSize(tv ? 18 : 15);
        navBar.addView(navTitle);
        TextView navTip = new TextView(this);
        navTip.setText("按功能分组");
        navTip.setTextColor(th.muted);
        navTip.setTextSize(tv ? 12 : 10);
        navTip.setPadding(0, 0, 0, dp(12));
        navBar.addView(navTip);
        for (int i = 0; i < ChatStyle.SETTING_SECTIONS.length; i++) {
            TextView item = new TextView(this);
            item.setText(ChatStyle.SETTING_SECTIONS[i]);
            item.setTextSize(tv ? 15 : 12);
            item.setPadding(dp(10), dp(9), dp(10), dp(9));
            // 手机端不设 focusableInTouchMode：第一次点击只会被吃掉去抢焦点，得点两次才出内容。
            // TV 端才需要可聚焦（遥控器靠焦点链走），并且焦点到哪一项就顺势切到哪一组。
            item.setFocusable(tv);
            item.setFocusableInTouchMode(tv);
            item.setId(View.generateViewId()); // TV 焦点链靠 getId() 串上下，导航项必须有 id
            final int idx = i;
            item.setOnClickListener(v -> showSection(idx));
            item.setOnFocusChangeListener((v, hasFocus) -> {
                if (hasFocus && tv && activeSection != idx) v.post(() -> {
                    if (activeSection != idx) showSection(idx);
                });
            });
            if (tv) focusables.add(item);
            navItems.add(item);
            navBar.addView(item, new LinearLayout.LayoutParams(-1, -2));
        }
        outer.addView(navBar);
        // 右侧：先备好六张空卡片（各自套 ScrollView），再让 buildUI() 把控件直接填进来
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setPadding(dp(14), pad, pad, pad);
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int navW = dp(tv ? 200 : 150);
        right.setLayoutParams(new LinearLayout.LayoutParams(Math.max(dp(240), screenW - navW), ViewGroup.LayoutParams.MATCH_PARENT));
        TextView heading = new TextView(this);
        heading.setText("交流设置 · 体验优化");
        heading.setTextColor(th.pri);
        heading.setTextSize(tv ? 18 : 15);
        heading.setPadding(0, 0, 0, dp(10));
        right.addView(heading);
        cardsHost = right;
        cardScrolls = new View[ChatStyle.SETTING_SECTIONS.length];
        for (int i = 0; i < cardScrolls.length; i++) {
            ScrollView box = new ScrollView(this);
            box.setFillViewport(true);
            box.setLayoutParams(new LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.MATCH_PARENT));
            LinearLayout card = new LinearLayout(this);
            card.setOrientation(LinearLayout.VERTICAL);
            card.setPadding(dp(12), dp(12), dp(12), dp(12));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(th.card);
            bg.setCornerRadius(th.radius);
            bg.setStroke(Math.max(1, dp(1)), th.stroke);
            card.setBackground(bg);
            box.addView(card, new ScrollView.LayoutParams(-1, -2));
            sectionCards.add(card);
            cardScrolls[i] = box;
            right.addView(box);
        }
        // 关键：控件从出生就落在对应分组卡片里，不再「先建线性列表再搬家」
        buildingNewUI = true;
        buildUI(); // 内部 addSection/addCheck/addButton/... 会写进 buildCard
        buildingNewUI = false;
        buildCard = null;
        // 手机端专属的「锁屏与后台」在 TV 端没有控件：给个占位说明并把导航项置灰，
        // 免得遥控器拨到这一组时右侧一片空白，看着又像没内容。
        for (int i = 0; i < sectionCards.size(); i++) {
            if (sectionCards.get(i).getChildCount() > 0) continue;
            TextView empty = new TextView(this);
            empty.setText("该分类在本端暂无设置项");
            empty.setTextColor(0xFF888888);
            empty.setTextSize(tv ? 16 : 13);
            sectionCards.get(i).addView(empty);
            navItems.get(i).setAlpha(0.5f);
        }
        // buildUI() 的 updateVoiceHint→rebuildTvFocus 可能已按线性顺序设过旧上下链，清掉再重建
        for (LinearLayout card : sectionCards) clearFocusChain(card);
        com.fongmi.android.tv.utils.DebugLog.d("ChatSetting", "新 UI 分组控件数："
                + sectionCards.get(0).getChildCount() + "/" + sectionCards.get(1).getChildCount() + "/"
                + sectionCards.get(2).getChildCount() + "/" + sectionCards.get(3).getChildCount() + "/"
                + sectionCards.get(4).getChildCount() + "/" + sectionCards.get(5).getChildCount());
        outer.addView(right); // 右侧内容列必须加进外层容器，否则左边导航再怎么点右边都是空的
        showSection(0);
        if (!tv) applyInsets(outer, pad);
        if (tv) setupTvFocus();
        // 布局体检日志：右侧一整列没内容时，靠这几行看清尺寸与可见性
        outer.post(() -> com.fongmi.android.tv.utils.DebugLog.d("ChatSetting", "新 UI 布局：outer="
                + outer.getWidth() + "x" + outer.getHeight() + " nav=" + navBar.getWidth()
                + " right=" + right.getWidth() + "x" + right.getHeight()
                + " 可见分组=" + activeSection + " box=" + cardScrolls[activeSection].getWidth()
                + "x" + cardScrolls[activeSection].getHeight() + " vis=" + cardScrolls[activeSection].getVisibility()
                + " 卡片子数=" + sectionCards.get(activeSection).getChildCount()));
        return outer;
    }

    /** 递归清掉 buildUI() 阶段留下的旧焦点链，交给 rebuildNewTvFocus() 按可见分组重建 */
    private void clearFocusChain(View v) {
        v.setNextFocusUpId(View.NO_ID);
        v.setNextFocusDownId(View.NO_ID);
        v.setNextFocusLeftId(View.NO_ID);
        v.setNextFocusRightId(View.NO_ID);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) clearFocusChain(g.getChildAt(i));
        }
    }

    /** addSection 生成的标题 TextView 带专属 tag，搬家时用它识别分组边界（不依赖文字颜色） */
    private boolean isSectionTitle(View v) {
        Object tag = v.getTag();
        return tag instanceof String && ((String) tag).startsWith("chat_section:");
    }

    /** 旧代码里的小节名 → 新 UI 的六个分类 */
    private int sectionOf(String text) {
        if (text.contains("服务器") || text.contains("昵称") || text.contains("频道")) return 0;
        if (text.contains("界面风格")) return 1;
        if (text.contains("通知") || text.contains("浮层")) return 2;
        if (text.contains("自动播放语音") || text.contains("语音消息音量")) return 3;
        if (text.contains("锁屏") || text.contains("后台与开机")) return 4;
        return 5; // 未读提醒 / 本机缓存
    }

    private void showSection(int idx) {
        activeSection = idx;
        if (cardScrolls == null) return;
        for (int i = 0; i < cardScrolls.length; i++) cardScrolls[i].setVisibility(i == idx ? View.VISIBLE : View.GONE);
        applySettingTheme();
        if (Util.isLeanback()) rebuildNewTvFocus(); // 分组换了，焦点链必须跟着换，别留在隐藏分组里
    }

    /** 新 UI 的主题换肤：导航选中态、卡片底、文字与控件配色，一次刷完；旧 UI 直接返回 */
    private void applySettingTheme() {
        if (navBar == null) return;
        ChatStyle.SettingTheme th = ChatStyle.settingTheme();
        navBar.setBackgroundColor(th.nav);
        View root = navBar.getRootView();
        for (int i = 0; i < navItems.size(); i++) {
            TextView item = navItems.get(i);
            boolean sel = i == activeSection;
            android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
            GradientDrawable on = new GradientDrawable();
            on.setColor(th.navSel);
            on.setCornerRadius(th.radius);
            on.setStroke(Math.max(2, dp(2)), th.accent);
            GradientDrawable off = new GradientDrawable();
            off.setColor(sel ? th.navSel : th.card);
            off.setCornerRadius(th.radius);
            sld.addState(new int[]{android.R.attr.state_focused}, on);
            sld.addState(new int[]{android.R.attr.state_pressed}, on);
            sld.addState(new int[]{}, off);
            item.setBackground(sld);
            item.setTextColor(sel ? th.accent : th.pri);
        }
        for (LinearLayout card : sectionCards) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(th.card);
            bg.setCornerRadius(th.radius);
            bg.setStroke(Math.max(1, dp(1)), th.stroke);
            card.setBackground(bg);
            applyThemeToChildren(card, th);
        }
    }

    /** 递归把主题色刷到卡片内原有控件：TextView 文字、EditText 输入框、Button / CheckBox 底色 */
    private void applyThemeToChildren(View v, ChatStyle.SettingTheme th) {
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) applyThemeToChildren(g.getChildAt(i), th);
            return;
        }
        if (v instanceof EditText) {
            EditText e = (EditText) v;
            e.setTextColor(th.pri);
            e.setHintTextColor(th.hint);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(th.input);
            bg.setCornerRadius(th.radius);
            bg.setStroke(Math.max(1, dp(1)), th.stroke);
            e.setBackground(bg);
        } else if (v instanceof CheckBox) {
            ((CheckBox) v).setTextColor(th.pri);
        } else if (v instanceof Button) {
            Button b = (Button) v;
            // TV 遥控器需要看得见的焦点态：常态底色 + 聚焦时主题色描边，用 StateListDrawable 一起给
            android.graphics.drawable.StateListDrawable sld = new android.graphics.drawable.StateListDrawable();
            GradientDrawable on = new GradientDrawable();
            on.setColor(th.navSel);
            on.setCornerRadius(th.radius);
            on.setStroke(Math.max(2, dp(2)), th.accent);
            GradientDrawable off = new GradientDrawable();
            off.setColor(th.cardAlt);
            off.setCornerRadius(th.radius);
            sld.addState(new int[]{android.R.attr.state_focused}, on);
            sld.addState(new int[]{android.R.attr.state_pressed}, on);
            sld.addState(new int[]{}, off);
            b.setBackground(sld);
            b.setTextColor(th.accent);
        } else if (v instanceof TextView) {
            TextView t = (TextView) v;
            int c = t.getCurrentTextColor();
            // 权限说明（暖黄）与危险项（红）保留原语义色，其余按主/次文字归位
            if (c == 0xFFFFD54F || c == 0xFFFF4444) return;
            t.setTextColor(c == 0xFF888888 || c == 0xFFAAAAAA ? th.muted : th.pri);
        }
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
        if (!buildingNewUI) root.addView(title, titleLp);

        TextView tip = new TextView(this);
        tip.setText("改动即时生效，无需保存。");
        tip.setTextColor(0xFFAAAAAA);
        tip.setTextSize(tv ? 15 : 13);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(-2, -2);
        tipLp.bottomMargin = dp(18);
        if (!buildingNewUI) root.addView(tip, tipLp);

        addSection(root, "服务器设置");
        // 新装默认留空（交流模块不启用）；hint 只说格式，不带任何默认域名，
        // 否则用户清空后还被提示填回某个地址，"清空"就没意义了（马先生 2026-12-15）
        serverEdit = addField(root, "交流服务器", ChatConfig.server(), "留空则不启用交流");
        // 录入后即校验、归一化并落盘：用户贴了完整地址、带 /ws 路径、甚至粘了两层协议头，
        // 失焦时统一归一化成一层协议写回输入框，绝不会再拼成 https://https://…；
        // 只有地址真变了才重连，避免每敲一个字符就把聊天连接断一次。
        serverEdit.setOnFocusChangeListener((v, hasFocus) -> { if (!hasFocus) commitServer(); });
        addHint(root, "交流数据中继服务器地址。");

        addSection(root, "界面风格");
        // 马先生 2026-12-23：一个按钮给四个选项，点选即执行，不要任何说明与提示。
        // 默认「跟随系统」（暗色→暗色方案、亮色→明亮方案），粉色方案只能手动选。
        styleBtn = addButton(root, styleLabel(), v -> chooseStyle());
        // 新 / 旧 UI 风格开关（马先生 2026-12-23）：TV 默认新 UI、手机默认旧 UI，手动选择优先。
        // 放在「界面风格」组里，两端都有；切完重建当前页面，落盘即时生效。
        addButton(root, uiStyleLabel(), v -> chooseUIStyle());

        addSection(root, "昵称设置");
        nickEdit = addField(root, "昵称", ChatConfig.nick(), "用于消息显示的昵称");
        nickEdit.setOnFocusChangeListener((v, hasFocus) -> { if (!hasFocus) persistAll(); });

        addSection(root, "频道设置");
        channelView = new TextView(this);
        channelView.setText(TextUtils.isEmpty(ChatConfig.channel()) ? "未选择频道" : ChatConfig.channel());
        channelView.setTextColor(0xFFDDDDDD);
        channelView.setTextSize(tv ? 18 : 15);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(-2, -2);
        chLp.bottomMargin = dp(8);
        host(root).addView(channelView, chLp);
        addButton(root, "切换 / 添加频道", v -> chooseChannel());
        addButton(root, "频道管理 / 清理记录", v -> manageChannels());

        addSection(root, "消息通知设置");
        notifyBox = addCheck(root, "新消息通知（交流页外弹出系统通知）", ChatConfig.notifyOnPlay());
        toneBox = addCheck(root, "新消息提示音（交流页打开时自动静音）", ChatConfig.msgTone());
        // 音源选择：默认「一声光」（原两声「咣咣」已裁成一声），猫叫只作备选
        pendingTone = ChatConfig.tone();
        tonePickBtn = addButton(root, toneLabel(), v -> chooseTone());
        addButton(root, "试听当前提示音", v -> com.fongmi.android.tv.utils.Notify.playChatTone(pendingTone));
        // 「滋」那声启麦音的音量单独可调（马先生 2026-12-04：默认 50%，太响可再往下调）
        pendingSepVolume = ChatConfig.sepVolume();
        sepVolBtn = addButton(root, sepVolumeLabel(), v -> chooseSepVolume());
        addHint(root, "新消息提示音与音量，选中即可试听。");
        muteFullBox = addCheck(root, "全屏播放时新消息静音", ChatConfig.muteFullscreen());
        overlayBox = addCheck(root, "播放时显示交流浮层", ChatConfig.overlayOnPlay());
        addHint(root, "交流页在前台时不弹通知、不响铃。");

        addSection(root, "自动播放语音设置");
        autoVoiceBox = addCheck(root, "自动播放语音消息（任何状态下）", ChatConfig.autoPlayVoice());
        noVoiceFullBox = addCheck(root, "全屏观影时不自动播放语音消息", ChatConfig.noAutoVoiceFullscreen());
        voiceHint = addHint(root, "");
        addButton(root, "试听「滋」一声（按上面选的音量）", v -> com.fongmi.android.tv.utils.Notify.playVoiceSep(pendingSepVolume));
        addHint(root, "收到语音消息时自动播放，播前响一声启麦音。");

        // 辅助开关（马先生 2026-12-15）：压制系统音频，让其它 App 的媒体声音给语音让路
        voiceAssistBox = addCheck(root, "自动播放语音时压制系统音频", ChatConfig.voiceAssist());
        voiceAssistBox.setOnCheckedChangeListener((button, checked) -> {
            if (refreshing) return;
            persistAll();
        });
        addHint(root, "播语音前把其它 App 的媒体音量压到约 20%，语音按增益播放，播完自动恢复。");

        // 语音消息播放增益：与「间隔提示音音量」是两套，只调语音消息本身
        pendingVoiceGain = ChatConfig.voiceGain();
        voiceGainBtn = addButton(root, voiceGainLabel(), v -> chooseVoiceGain());
        addHint(root, "语音消息音量增益，默认 120%，下一条语音生效。");
        // 两级开关不是并列关系：总开关关时例外项无意义，置灰并明确说明，避免用户以为勾了就生效。
        // 另外「锁屏语音键」依赖这个总开关：关掉它就必须连带关闭锁屏键，否则功能会静默失效。
        autoVoiceBox.setOnCheckedChangeListener((button, checked) -> {
            updateVoiceHint();
            persistAll(); // TV 端同样要落盘：下面 lockBox 为 null 时不能提前 return 掉
            if (lockLinking || lockBox == null) { updateLockMode(); updateLockHint(); return; }
            if (!checked && lockBox.isChecked()) {
                lockLinking = true;
                lockBox.setChecked(false);
                lockLinking = false;
                persistAll(); // 联动关掉的锁屏键也要即时落盘
                ChatLockService.sync(this);
                Toast.makeText(this, "已同时关闭「锁屏界面显示语音键」", Toast.LENGTH_SHORT).show();
            }
            updateLockMode();
            updateLockHint();
        });

        // 锁屏界面：仅手机端。TV 盒子没有亮屏/锁屏这套交互，整个小节都不显示。
        if (!tv) {
            // 锁屏媒体卡片：与下面的全屏锁屏页是两条独立路子，不互相依赖、不互相跳转。
            // 默认打开（马先生 2026-12-03）：装上新版点亮锁屏就能看到这张卡片。
            addSection(root, "锁屏媒体卡片（仅手机端，默认开）");
            mediaCardBox = addCheck(root, "在锁屏通知栏显示媒体控制卡片", ChatConfig.mediaCard());
            addHint(root, "锁屏通知栏的控制卡片，点麦克风可录发语音。");

            addSection(root, "锁屏界面（仅手机端）");
            lockBox = addCheck(root, "锁屏界面显示语音键", ChatConfig.lockVoice());
            lockBox.setOnCheckedChangeListener((button, checked) -> onLockVoiceToggle(checked));
            lockHint = addHint(root, "");
            // 必要的权限清单：编号逐条列、加粗加亮。点亮屏幕却弹不出锁屏页，多数是下面几项没给全，
            // 尤其小米 / 红米的「后台弹出界面」。点下方按钮可逐项检查跳转。
            addPermissionHint(root, "必要权限（缺一项就可能弹不出锁屏页，请逐项确认）：\n"
                    + "1. 录音权限 —— 按住说话要用；\n"
                    + "2. 通知权限 —— 亮屏那条通知要能发出来；\n"
                    + "3. 全屏通知权限 —— 锁屏上弹出语音页要用；\n"
                    + "4. 后台弹出界面（小米 / 红米必开）—— 系统设置里允许本 APP 在后台弹出界面，否则点亮屏幕经常弹不出来；\n"
                    + "5. 自启动 / 后台运行 / 忽略电池优化 —— 开了「后台常驻服务」「开机自动启动」时尤其要允许，否则进程被冻结后不再亮屏拉起。\n"
                    + "缺哪项点下方「锁屏界面：权限与后台设置」逐项检查。");

            // 副选项：在锁屏界面显示消息
            lockMsgBox = addCheck(root, "在锁屏界面显示消息", ChatConfig.showLockMessage());
            lockMsgBox.setOnCheckedChangeListener((button, checked) -> onLockMsgToggle(checked));
            addHint(root, "锁屏页显示最近消息，会明文显示内容。");

            // 后台与开机：两项默认全关。本 APP 的交流只是辅助功能，多数人不需要常驻服务 / 开机自启。
            addSection(root, "后台与开机（默认全关，按需开启）");
            lockFgBox = addCheck(root, "后台常驻服务（任何时刻亮屏都能弹）", ChatConfig.lockForeground());
            lockBootBox = addCheck(root, "开机自动启动（重启后自动恢复）", ChatConfig.lockBoot());
            lockModeHint = addHint(root, "");
            lockFgBox.setOnCheckedChangeListener((button, checked) -> onLockFgToggle(checked));
            lockBootBox.setOnCheckedChangeListener((button, checked) -> onLockBootToggle(checked));

            addButton(root, "锁屏界面：权限与后台设置", v -> checkLockSpecialPermissions());
            addHint(root, "锁屏点亮屏幕时出现语音键，按住说话、松手发送。");
        }

        addSection(root, "未读提醒");
        badgeBox = addCheck(root, "首页交流图标显示未读提醒", ChatConfig.badgeEnabled());

        // 没有自定义联动的开关统一挂「即时落盘」；只有需要立刻对齐运行状态的项才补副作用，
        // 自动播放总开关与锁屏那一组在各自的 listener 里落盘。手机 / TV 两端都走这一套。
        bindCheck(notifyBox, null);
        bindCheck(toneBox, null);
        bindCheck(muteFullBox, null);
        bindCheck(overlayBox, null);
        bindCheck(noVoiceFullBox, null);
        bindCheck(badgeBox, () -> ChatEvent.unread());
        bindCheck(mediaCardBox, () -> ChatMediaCard.get().sync());

        addSection(root, "本机缓存");
        addButton(root, "清除交流模块缓存", v -> confirmClearCache());
        addHint(root, "清空本机对话记录、语音与附件缓存，设置保留。");

        // 改动即时生效，底部「保存 / 返回」两个按钮已去掉（马先生 2026-12-04）。
        // TV 端焦点链只串页面里真实存在的输入项，链尾回到链首闭环，不再一路拨到最底。
        if (tv && !buildingNewUI) setupTvFocus();
        if (!tv && !buildingNewUI) applyInsets(root, pad);
        updateVoiceHint(); // 放在焦点链建好之后，让置灰项同时退出 TV 遥控器焦点
        updateLockMode();
        updateLockHint();
        uiReady = true;
        return scroll;
    }

    // ---------- 锁屏语音键：联动、权限与后台设置（仅手机端会走到，TV 端 lockBox / lockHint 恒为 null） ----------

    private void setCheckedQuiet(CheckBox box, boolean value) {
        if (box != null && box.isChecked() != value) box.setChecked(value);
    }

    /**
     * 三级联动的显示层：总开关关 → 两个子项置灰（保留勾选，打开总开关后恢复）；
     * 常驻服务关 → 开机自启也置灰（没有常驻服务可恢复，开机自启毫无意义）。
     * 文案直接把当前模式讲清楚，避免用户以为勾了就一直生效。
     */
    private void updateLockMode() {
        if (lockBox == null || lockFgBox == null || lockBootBox == null || lockModeHint == null) return;
        boolean on = lockBox.isChecked();
        boolean fg = lockFgBox.isChecked();
        boolean bootOn = on && fg;
        if (lockMsgBox != null) {
            lockMsgBox.setEnabled(on);
            lockMsgBox.setAlpha(on ? 1f : 0.45f);
        }
        lockFgBox.setEnabled(on);
        lockFgBox.setAlpha(on ? 1f : 0.45f);
        lockBootBox.setEnabled(bootOn);
        lockBootBox.setAlpha(bootOn ? 1f : 0.45f);
        if (!on) {
            lockModeHint.setText("未开启：显示消息、后台与开机暂不生效。");
        } else if (!fg) {
            lockModeHint.setText("当前：仅 APP 运行期间有效。");
        } else {
            lockModeHint.setText("当前：后台常驻。会有一条低打扰常驻通知保持亮屏监听，任何时刻点亮屏幕都能弹出语音键。"
                    + (lockBootBox.isChecked()
                        ? "已开启开机自启，重启后自动恢复（小米等机型还需在系统里允许自启动 / 后台运行）。"
                        : "未开启开机自启，重启后需手动打开一次 APP 才恢复常驻。"));
        }
    }

    /** 副选项：打开时把「锁屏会明文显示消息内容」讲清楚，不需要额外权限，即时生效 */
    private void onLockMsgToggle(boolean checked) {
        if (lockLinking) return;
        persistAll();
        if (checked) Toast.makeText(this,
                "锁屏上会直接显示所选频道的消息内容，点亮屏幕的人都能看到；已即时生效",
                Toast.LENGTH_LONG).show();
        updateLockMode();
        updateLockHint();
    }

    /** 常驻服务是开机自启的前提：关掉它就必须连带关掉开机自启，别留个永远不生效的开关 */
    private void onLockFgToggle(boolean checked) {
        if (lockModeLinking) { updateLockMode(); return; }
        persistAll();
        if (!checked && lockBootBox.isChecked()) {
            lockModeLinking = true;
            lockBootBox.setChecked(false);
            lockModeLinking = false;
            persistAll(); // 联动关掉的开机自启也要即时落盘
            Toast.makeText(this, "开机自动启动需常驻服务，已同时关闭", Toast.LENGTH_SHORT).show();
        }
        ChatLockService.sync(this); // 常驻服务开关直接影响前台服务，必须立刻对齐
        updateLockMode();
    }

    private void onLockBootToggle(boolean checked) {
        if (lockModeLinking) return;
        persistAll();
        if (checked) Toast.makeText(this,
                "还需要在系统设置里允许本应用自启动 / 后台运行，否则部分机型重启后仍不会生效", Toast.LENGTH_LONG).show();
        updateLockMode();
    }

    /**
     * 打开「锁屏界面显示语音键」时的强制联动：用户要求「要打开此选项，系统提示必须打开任何状态下的
     * 自动语音播报，用户同意则自动勾选」。这里在勾选瞬间弹确认：同意才把总开关一并勾上、锁屏键留在开；
     * 取消 / 返回都把锁屏键弹回去。权限也在这一刻申请，避免开启后才发现锁屏页弹不出来。
     * 开关即时落盘：弹确认期间本机已按勾选值生效，取消则由 revertLockBox 回写关闭。
     */
    private void onLockVoiceToggle(boolean checked) {
        if (lockLinking) { updateLockMode(); updateLockHint(); return; }
        persistAll();
        updateLockMode();
        if (!checked) { updateLockHint(); ChatLockService.sync(this); return; }
        if (!autoVoiceBox.isChecked()) {
            new AlertDialog.Builder(this)
                    .setTitle("需要先开启自动语音播报")
                    .setMessage("「锁屏界面显示语音键」依赖「自动播放语音消息（任何状态下）」：锁屏页发完语音后，对方回复的语音要能自动播出来，锁屏上才听得见。\n\n是否同时勾选「自动播放语音消息（任何状态下）」？")
                    .setPositiveButton("同意并开启", (d, w) -> {
                        lockLinking = true;
                        autoVoiceBox.setChecked(true);
                        lockLinking = false;
                        persistAll(); // 联动勾上的自动播放也要即时落盘
                        ChatLockService.sync(this);
                        updateVoiceHint();
                        updateLockHint();
                        requestLockPermissions();
                    })
                    .setNegativeButton("取消", (d, w) -> revertLockBox())
                    .setOnCancelListener(d -> revertLockBox())
                    .show();
            return;
        }
        updateLockHint();
        ChatLockService.sync(this);
        requestLockPermissions();
    }

    /** 联动弹窗取消 / 返回：把锁屏键弹回关闭，setChecked 会回调自己的 listener，用标志位防递归 */
    private void revertLockBox() {
        if (lockBox == null) return;
        lockLinking = true;
        lockBox.setChecked(false);
        lockLinking = false;
        persistAll(); // 回写关闭状态，别留下一个「看着关了、配置还是开」的幽灵开关
        ChatLockService.sync(this);
        updateLockHint();
    }

    /** 锁屏语音键小节的状态说明：把「缺哪个权限」直接写在页面上，省得用户去猜为什么锁屏没弹 */
    private void updateLockHint() {
        if (lockHint == null || lockBox == null) return;
        if (!lockBox.isChecked()) {
            lockHint.setText("状态：未开启。仅在 APP 运行期间有效，权限可点下方逐项检查。");
            return;
        }
        StringBuilder sb = new StringBuilder("状态：已开启（改动即时生效）。");
        boolean clean = true;
        if (!autoVoiceBox.isChecked()) { sb.append("缺「自动播放语音消息（任何状态下）」，锁屏页不会显示。"); clean = false; }
        if (!lockRecordOk()) { sb.append("缺录音权限。"); clean = false; }
        if (!lockNotifyOk()) { sb.append("缺通知权限。"); clean = false; }
        if (!lockFullScreenIntentOk()) { sb.append("缺全屏通知权限。"); clean = false; }
        if (!lockBatteryOk()) { sb.append("建议关闭电池优化，否则后台可能被系统冻结。"); clean = false; }
        if (clean) sb.append("权限已齐，锁屏点亮屏幕即可按住说话")
                .append(lockMsgBox != null && lockMsgBox.isChecked() ? "，上半部还会显示当前频道消息。" : "。");
        lockHint.setText(sb.toString());
    }

    private boolean lockRecordOk() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean lockNotifyOk() {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    /** 安卓 14 起 USE_FULL_SCREEN_INTENT 由用户在「特殊应用权限」里授予，不是声明了就自动给 */
    private boolean lockFullScreenIntentOk() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return true;
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.canUseFullScreenIntent();
        } catch (Throwable e) {
            return true;
        }
    }

    private boolean lockBatteryOk() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isIgnoringBatteryOptimizations(getPackageName());
        } catch (Throwable e) {
            return true;
        }
    }

    /** 勾选时申请运行时权限：录音 + 安卓 13 起的通知权限；特殊权限单独走设置页引导 */
    private void requestLockPermissions() {
        List<String> missing = new ArrayList<>();
        if (!lockRecordOk()) missing.add(Manifest.permission.RECORD_AUDIO);
        if (!lockNotifyOk()) missing.add(Manifest.permission.POST_NOTIFICATIONS);
        if (missing.isEmpty()) { updateLockHint(); return; }
        ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), REQ_LOCK_PERM);
    }

    /** 「权限与后台设置」：列出每一项当前状态，点缺的那一项直接跳到对应系统设置页 */
    private void checkLockSpecialPermissions() {
        boolean record = lockRecordOk();
        boolean notify = lockNotifyOk();
        boolean full = lockFullScreenIntentOk();
        boolean battery = lockBatteryOk();
        String[] items = {
                (record ? "✓ 录音权限：已授权" : "✗ 录音权限：点击申请"),
                (notify ? "✓ 通知权限：已授权" : "✗ 通知权限：点击申请 / 打开设置"),
                (full ? "✓ 全屏通知：已允许" : "✗ 全屏通知：点击打开设置（锁屏弹出语音页要用）"),
                (battery ? "✓ 电池优化：已忽略" : "✗ 电池优化：点击申请忽略（后台保活）"),
                "打开应用详情页（自启动 / 后台运行 / 省电策略）"
        };
        new AlertDialog.Builder(this)
                .setTitle("锁屏界面：权限与后台设置")
                .setMessage("小米 / 红米等机型还需在应用详情页里允许「自启动」和「后台运行」，否则重启后可能要先进一次 APP 才生效 —— 只有您打开了「开机自动启动」才需要这一步，默认并不需要。\n\n「自动播放语音消息（任何状态下）」也需保持开启，锁屏页才会显示。")
                .setItems(items, (d, which) -> {
                    switch (which) {
                        case 0:
                            if (!record) ActivityCompat.requestPermissions(this,
                                    new String[]{Manifest.permission.RECORD_AUDIO}, REQ_LOCK_PERM);
                            break;
                        case 1:
                            if (notify) break;
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                ActivityCompat.requestPermissions(this,
                                        new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_LOCK_PERM);
                            } else openLockSetting(notificationSettings());
                            break;
                        case 2:
                            if (!full) openLockSetting(fullScreenIntentSettings());
                            break;
                        case 3:
                            if (!battery) openLockSetting(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:" + getPackageName())));
                            break;
                        default:
                            openLockSetting(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    Uri.parse("package:" + getPackageName())));
                            break;
                    }
                })
                .setNegativeButton("关闭", null)
                .show();
    }

    private Intent notificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        return i;
    }

    private Intent fullScreenIntentSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:" + getPackageName()));
        }
        return notificationSettings();
    }

    /** 国产 ROM 不一定有对应的设置页，打不开就给一句提示，别让按钮点了没反应 */
    private void openLockSetting(Intent intent) {
        try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(intent);
        } catch (Throwable e) {
            Toast.makeText(this, "当前系统没有这个设置页，请在系统设置里手动允许通知与后台运行", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_LOCK_PERM) return;
        boolean ok = grantResults.length > 0;
        for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
        Toast.makeText(this, ok ? "权限已授予" : "有权限未授予，锁屏页面可能弹不出或无法录音", Toast.LENGTH_LONG).show();
        updateLockHint();
    }

    /** 新 UI 构建期把控件直接加进当前分组卡片；旧 UI 原样加进线性列表 */
    private LinearLayout host(LinearLayout root) {
        return buildingNewUI && buildCard != null ? buildCard : root;
    }

    private void addSection(LinearLayout root, String text) {
        if (buildingNewUI) {
            // 新 UI：切到对应分组卡片，小节标题由卡片自己承担，不再单独建 TextView
            int idx = sectionOf(text);
            buildCard = sectionCards.get(idx);
            return;
        }
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(0xFF7FB2FF);
        v.setTextSize(Util.isLeanback() ? 17 : 14);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.topMargin = dp(20);
        lp.bottomMargin = dp(8);
        host(root).addView(v, lp);
    }

    private EditText addField(LinearLayout root, String label, String value, String hint) {
        TextView tv = new TextView(this);
        tv.setText(label);
        tv.setTextColor(0xFFCCCCCC);
        tv.setTextSize(Util.isLeanback() ? 16 : 13);
        host(root).addView(tv, new LinearLayout.LayoutParams(-2, -2));
        EditText edit = new EditText(this);
        edit.setText(value == null ? "" : value);
        edit.setHint(hint);
        edit.setSingleLine(true);
        edit.setTextColor(Color.WHITE);
        edit.setHintTextColor(0xFF777777);
        edit.setId(View.generateViewId());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        host(root).addView(edit, lp);
        focusables.add(edit);
        return edit;
    }

    private Button addButton(LinearLayout root, String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setId(View.generateViewId());
        b.setOnClickListener(l);
        host(root).addView(b, new LinearLayout.LayoutParams(-1, -2));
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
        host(root).addView(v, lp);
        return v;
    }

    /**
     * 权限说明：编号 1. 2. 3. ... 逐条列出，加粗加亮（暖黄 + 深色底 + 留白），
     * 与普通灰色小字说明明显区分。马先生 2026-12-13 定：确认小米「后台弹出界面」开关
     * 打开后锁屏页明显能弹出，把必要的权限清单放到相关功能开关下，用编号 + 加粗加亮提示用户。
     */
    private TextView addPermissionHint(LinearLayout root, String text) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextColor(0xFFFFD54F);
        v.setTypeface(Typeface.DEFAULT_BOLD);
        v.setTextSize(Util.isLeanback() ? 15 : 13);
        v.setLineSpacing(dp(2), 1f);
        v.setPadding(dp(10), dp(8), dp(10), dp(8));
        v.setBackgroundColor(0x33335A00);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        host(root).addView(v, lp);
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
        if (navBar != null) { rebuildNewTvFocus(); return; }
        List<View> chain = new ArrayList<>();
        for (View v : focusables) if (v.isFocusable()) chain.add(v);
        int n = chain.size();
        if (n == 0) return;
        for (int i = 0; i < n; i++) {
            View v = chain.get(i);
            v.setNextFocusUpId(chain.get(i > 0 ? i - 1 : n - 1).getId());
            v.setNextFocusDownId(chain.get((i + 1) % n).getId());
        }
    }

    /**
     * 新 UI 的 TV 遥控器焦点（马先生 2026-12-23 / 12-24 特别关照）：
     * 左侧导航自己成一条上下闭环，右侧当前可见分组的控件自己成一条上下闭环，
     * 互不串线——拨到最后一个导航项再往下回到第一个，不会莫名钻进右侧内容。
     * 右键从导航进内容，左键从内容回当前选中的导航项；隐藏分组控件绝不进链。
     * 配合导航项的 OnFocusChangeListener，焦点到哪一组就顺势显示哪一组，不用再按 OK。
     */
    private void rebuildNewTvFocus() {
        List<View> chain = new ArrayList<>();
        for (TextView nav : navItems) chain.add(nav);
        if (activeSection >= 0 && activeSection < sectionCards.size()) {
            collectFocusable(sectionCards.get(activeSection), chain);
        }
        int navCount = navItems.size();
        int n = chain.size();
        if (n == 0) return;
        for (int i = 0; i < navCount; i++) {
            View v = chain.get(i);
            v.setFocusable(true);
            v.setFocusableInTouchMode(true);
            v.setNextFocusUpId(chain.get(i > 0 ? i - 1 : navCount - 1).getId());
            v.setNextFocusDownId(chain.get((i + 1) % navCount).getId());
            if (n > navCount) v.setNextFocusRightId(chain.get(navCount).getId());
        }
        if (n > navCount) {
            int m = n - navCount;
            for (int i = navCount; i < n; i++) {
                View v = chain.get(i);
                int k = i - navCount;
                v.setFocusable(true);
                v.setFocusableInTouchMode(true);
                v.setNextFocusUpId(chain.get(navCount + (k > 0 ? k - 1 : m - 1)).getId());
                v.setNextFocusDownId(chain.get(navCount + (k + 1) % m).getId());
                if (activeSection >= 0 && activeSection < navItems.size())
                    v.setNextFocusLeftId(navItems.get(activeSection).getId());
            }
        }
    }

    private void collectFocusable(View v, List<View> out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v.isFocusable() && !(v instanceof ViewGroup)) { out.add(v); return; }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) collectFocusable(g.getChildAt(i), out);
        }
    }

    private CheckBox addCheck(LinearLayout root, String text, boolean checked) {
        CheckBox c = new CheckBox(this);
        c.setText(text);
        c.setChecked(checked);
        c.setTextColor(0xFFDDDDDD);
        c.setTextSize(Util.isLeanback() ? 17 : 14);
        c.setId(View.generateViewId());
        host(root).addView(c, new LinearLayout.LayoutParams(-1, -2));
        focusables.add(c);
        return c;
    }

    /** TV 遥控器：把全部输入项串成一条上下闭环的焦点链（去掉保存按钮后链尾回到链首） */
    private void setupTvFocus() {
        if (navBar != null) { rebuildNewTvFocus(); navItems.get(0).post(() -> navItems.get(0).requestFocus()); return; }
        for (View v : focusables) {
            v.setFocusable(true);
            v.setFocusableInTouchMode(true);
            v.setBackgroundResource(R.drawable.selector_chat_focus);
        }
        int n = focusables.size();
        if (n == 0) return;
        for (int i = 0; i < n; i++) {
            View v = focusables.get(i);
            v.setNextFocusUpId(focusables.get(i > 0 ? i - 1 : n - 1).getId());
            v.setNextFocusDownId(focusables.get((i + 1) % n).getId());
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

    /**
     * 本页所有改动即时落盘：任何开关 / 输入变化都调一次，纯写 Prefers，不做重连等重活。
     * 副作用（重连、起停锁屏服务、对齐卡片、刷角标）只在对应项变化时单独触发，
     * 否则用户每拨一下开关都会把聊天连接断一次。手机 / TV 两端共用。
     */
    private void persistAll() {
        if (!uiReady || refreshing) return;
        String n = nickEdit.getText().toString().trim();
        if (!n.isEmpty()) ChatConfig.nick(n);
        ChatConfig.overlayOnPlay(overlayBox.isChecked());
        ChatConfig.notifyOnPlay(notifyBox.isChecked());
        ChatConfig.autoPlayVoice(autoVoiceBox.isChecked());
        ChatConfig.noAutoVoiceFullscreen(noVoiceFullBox.isChecked());
        ChatConfig.voiceAssist(voiceAssistBox.isChecked());
        ChatConfig.voiceGain(pendingVoiceGain);
        ChatConfig.msgTone(toneBox.isChecked());
        ChatConfig.tone(pendingTone);
        ChatConfig.sepVolume(pendingSepVolume);
        ChatConfig.muteFullscreen(muteFullBox.isChecked());
        ChatConfig.badgeEnabled(badgeBox.isChecked());
        // 锁屏语音键一组：仅手机端有；TV 端 lockBox 为 null，整段跳过。
        if (lockBox != null) {
            ChatConfig.lockVoice(lockBox.isChecked());
            ChatConfig.showLockMessage(lockMsgBox.isChecked());
            ChatConfig.lockForeground(lockFgBox.isChecked());
            ChatConfig.lockBoot(lockBootBox.isChecked());
        }
        if (mediaCardBox != null) ChatConfig.mediaCard(mediaCardBox.isChecked());
    }

    /** 服务器地址：失焦 / 退出页面时校验归一化并落盘；真变了才重连 */
    private void commitServer() {
        if (!uiReady || refreshing) return;
        String raw = serverEdit.getText().toString().trim();
        // 用户主动清空 = 停用交流模块：落盘空值并断开 WS。
        // 别把它和「填了非法值」混为一谈 —— 以前 fixed.isEmpty() 一律 return，
        // 清空根本不落盘，输入框显示空、回页面又被回填原值，等于清不掉。
        if (raw.isEmpty()) {
            if (!ChatConfig.server().isEmpty()) {
                ChatConfig.server("");
                ChatClient.get().restart();
                Toast.makeText(this, "交流服务器已清空，交流模块停用", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        String fixed = ChatConfig.normalizeServer(raw);
        if (fixed.isEmpty()) {
            // 非法值不落盘（沿用原值），输入框直接回填当前生效地址
            serverEdit.setText(ChatConfig.server());
            Toast.makeText(this, "服务器地址不合法，已恢复原值", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!fixed.equals(raw)) serverEdit.setText(fixed);
        if (!fixed.equals(ChatConfig.server())) {
            ChatConfig.server(fixed);
            ChatClient.get().restart();
        }
    }

    /** 没有自定义联动的开关统一挂「即时落盘」，需要对齐运行状态的再补一个副作用 */
    private void bindCheck(CheckBox box, Runnable after) {
        if (box == null) return;
        box.setOnCheckedChangeListener((button, checked) -> {
            if (refreshing) return;
            persistAll();
            if (after != null) after.run();
        });
    }

    /** 按钮文案只显示当前生效的选项，不带任何说明 */
    private String styleLabel() {
        if (ChatConfig.followSystem()) return "界面风格：跟随系统";
        String s = ChatConfig.styleManual();
        if (ChatStyle.STYLE_PINK.equals(s)) return "界面风格：粉色方案";
        if (ChatStyle.STYLE_LIGHT.equals(s)) return "界面风格：明亮方案";
        return "界面风格：暗色方案";
    }

    private String uiStyleLabel() {
        return "设置页 UI 风格：" + (ChatConfig.newSettingUI() ? "新 UI（分类导航）" : "旧 UI（线性列表）") + "（点击切换）";
    }

    /** 新 / 旧 UI 两选项直接点选执行，选中即落盘并重建页面（无多余提示） */
    private void chooseUIStyle() {
        String[] labels = ChatConfig.defaultNewSettingUI()
                ? new String[]{"新 UI 风格（分类导航，本端默认）", "旧 UI 风格（线性列表）"}
                : new String[]{"新 UI 风格（分类导航）", "旧 UI 风格（线性列表，本端默认）"};
        new AlertDialog.Builder(this)
                .setItems(labels, (d, which) -> {
                    boolean wantNew = which == 0;
                    if (wantNew == ChatConfig.newSettingUI()) return;
                    ChatConfig.newSettingUI(wantNew);
                    recreate();
                })
                .show();
    }

    /**
     * 四个选项直接点选执行（马先生 2026-12-23）：跟随系统 / 粉色方案 / 暗色方案 / 明亮方案。
     * 不弹说明、不弹提示、不给 Toast，选中即落盘并刷新按钮文案；返回交流页即时生效。
     * ⚠️ 只用 setItems 不设 setMessage：AppCompat 对话框里 setMessage 会把列表挤没，
     * 之前「只有一个提示、没有选项」就是这个原因。TV 遥控器点选即执行的口径与分享选频道一致。
     */
    private void chooseStyle() {
        String[] labels = {"跟随系统", "粉色方案", "暗色方案", "明亮方案"};
        new AlertDialog.Builder(this)
                .setItems(labels, (d, which) -> {
                    if (which == 0) ChatConfig.followSystem(true);
                    else ChatConfig.styleManual(which == 1 ? ChatStyle.STYLE_PINK
                            : which == 2 ? ChatStyle.STYLE_AURORA : ChatStyle.STYLE_LIGHT);
                    if (styleBtn != null) styleBtn.setText(styleLabel());
                })
                .show();
    }

    private String toneLabel() {
        return "提示音：" + (ChatConfig.TONE_MEOW.equals(pendingTone) ? "奶声猫叫" : "一声光") + "（点击切换）";
    }

    private String sepVolumeLabel() {
        return "间隔提示音音量大小：" + pendingSepVolume + "%"
                + (pendingSepVolume == 0 ? "（静音）" : "") + "（点击调整，默认 50%）";
    }

    /** 「滋」间隔提示音音量单选：选中即按该音量试听一声并即时落地；本机独有，不参与同步 */
    private void chooseSepVolume() {
        // 马先生 12-16：往下按 5% 递增补档（0/5/10/15/20/25/50/75/100），可压到很小声；
        // 0% 静音档仍保留（不发声但保留语音间隔节奏）
        final int[] values = {0, 5, 10, 15, 20, 25, 50, 75, 100};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] + "%"
                    + (values[i] == 0 ? "（静音，不发声但保留语音间隔）" : "")
                    + (values[i] == 50 ? "（默认，原来的一半）" : "")
                    + (values[i] == 100 ? "（原来的音量）" : "");
        }
        // 12-16：TV 遥控器上 setSingleChoiceItems 的方向键只移焦点、不触发回调，
        // 容易「以为选了其实没落盘」。改成 setItems 点选即执行（与分享选频道同一套 TV 口径）。
        new AlertDialog.Builder(this)
                .setTitle("间隔提示音音量大小")
                .setItems(labels, (d, which) -> {
                    pendingSepVolume = values[which];
                    persistAll();
                    sepVolBtn.setText(sepVolumeLabel());
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "间隔音音量落地 " + pendingSepVolume + "%");
                    com.fongmi.android.tv.utils.Notify.playVoiceSep(pendingSepVolume);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 提示音音源单选：选中即试听并即时落地，改动即时生效 */
    private void chooseTone() {
        String[] labels = {"一声光（默认）", "奶声猫叫（备选）"};
        String[] values = {ChatConfig.TONE_GUANGGUANG, ChatConfig.TONE_MEOW};
        int current = ChatConfig.TONE_MEOW.equals(pendingTone) ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("新消息提示音")
                .setSingleChoiceItems(labels, current, (d, which) -> {
                    pendingTone = values[which];
                    persistAll();
                    tonePickBtn.setText(toneLabel());
                    com.fongmi.android.tv.utils.Notify.playChatTone(pendingTone);
                    d.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** 语音消息播放增益单选：50%~500%，默认 120%，选中即落盘并即时生效；本机独有、不参与同步 */
    private void chooseVoiceGain() {
        // 马先生 12-16：上限从 200% 提到 500%，投影/主线 TV 上语音偏小能拉得上来
        final int[] values = {50, 75, 100, 120, 150, 200, 250, 300, 400, 500};
        String[] labels = new String[values.length];
        for (int i = 0; i < values.length; i++) {
            labels[i] = values[i] + "%" + (values[i] == 100 ? "（原始音量）" : "")
                    + (values[i] == 120 ? "（默认）" : "");
        }
        // 12-16：同间隔音，TV 遥控器改 setItems 点选即落盘，并打一条落地日志便于验证
        new AlertDialog.Builder(this)
                .setTitle("语音消息音量增益")
                .setItems(labels, (d, which) -> {
                    pendingVoiceGain = values[which];
                    persistAll();
                    voiceGainBtn.setText(voiceGainLabel());
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音增益落地 " + pendingVoiceGain + "%");
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private String voiceGainLabel() {
        return "语音消息音量增益：" + pendingVoiceGain + "%"
                + (pendingVoiceGain == ChatConfig.VOICE_GAIN_DEFAULT ? "（默认）" : "");
    }


    private void chooseChannel() {
        EditText edit = new EditText(this);
        edit.setHint("切换 / 添加频道（" + ChatCrypto.channelHint() + "）");
        edit.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("切换 / 添加频道")
                .setView(edit)
                .setPositiveButton("确定", (d, w) -> {
                    String name = edit.getText().toString().trim();
                    String err = ChatCrypto.channelRuleError(name);
                    if (err != null) {
                        Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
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
        // 频道列表点开是「这个频道要做什么」：单独清理、仅退出、退出并删记录。
        // 两个清理功能按钮放在同一层，按频道 / 全部两种粒度，避免用户到处找入口。
        new AlertDialog.Builder(this)
                .setTitle("频道管理")
                .setItems(chs, (d, which) -> channelActions(chs[which]))
                .setPositiveButton("全部清理", (d, w) -> confirmClearCache())
                .setNeutralButton("按频道清理记录及附件", (d, w) -> chooseChannelToClear(chs))
                .setNegativeButton("关闭", null)
                .show();
    }

    /** 点某个频道：单独清理 / 仅退出 / 退出并删记录，三个动作分清楚，别把「清理」和「退出」混成一个 */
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

    /** 「按频道清理」按钮：先选频道再确认，避免误清当前正在用的频道 */
    private void chooseChannelToClear(String[] chs) {
        new AlertDialog.Builder(this)
                .setTitle("按频道清理记录及附件")
                .setMessage("选择要清理的频道。只清该频道在本机的记录与附件，不退出频道，其它频道和设置不受影响。")
                .setItems(chs, (d, which) -> confirmClearChannel(chs[which]))
                .setNegativeButton("取消", null)
                .show();
    }

    /** 按频道清理不可恢复，二次确认；明确不退出频道、不动其它频道和云端 */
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

    /** 全部清理 = 清空本机全部频道记录与附件，误触代价高，必须二次确认；与「频道管理 → 全部清理」共用 */
    private void confirmClearCache() {
        new AlertDialog.Builder(this)
                .setTitle("全部清理")
                .setMessage("将清空全部频道在本机的对话记录、语音 / 图片 / 附件缓存，以及首页未读角标。\n\n服务器地址、昵称、已加入频道、各项开关和同步设置都会保留，服务端与其它设备上的消息不受影响。\n\n本机清掉的记录无法恢复；服务端仍在暂存期内的消息，下次进入交流页或重连时会自动补回。")
                .setPositiveButton("确认全部清理", (d, w) -> doClearCache())
                .setNegativeButton("取消", null)
                .show();
    }

    private void doClearCache() {
        // 清库 + 删文件都在后台，避免 TV 盒子上大量文件 IO 卡住主线程
        new Thread(() -> {
            int n = ChatManager.get().clearCache();
            runOnUiThread(() -> Toast.makeText(getApplicationContext(),
                    "交流缓存已清除，删除 " + n + " 个缓存文件", Toast.LENGTH_SHORT).show());
        }, "chat-clear-cache").start();
    }

    private void quit(String name, boolean delete) {
        // leave() 内部 removeChannel 会在退出当前频道时顺手清空 chat_channel，
        // 所以要先把退出前的当前频道存下来，否则下面用 ChatConfig.channel() 判断永远不成立、显示不更新。
        String current = ChatConfig.channel();
        ChatClient.get().leave(name);
        // 删本地记录时把该频道的附件一起清掉，避免留下永远没人引用的孤儿密文 / 明文文件
        if (delete) ChatManager.get().clearChannel(name, false);
        ChatConfig.removeChannel(name);
        if (name.equals(current)) channelView.setText("未选择频道");
        ChatClient.get().checkSettings();
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }
}
