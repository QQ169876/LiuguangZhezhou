package com.fongmi.android.tv.chat;

import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.view.View;

/**
 * 交流模块界面风格（马先生 2026-12-23 定）：三套配色方案，默认「流光青蓝」。
 * <p>
 * A 少女粉（pink）：奶油粉底 + 马卡龙气泡 + 玫粉焦点；
 * B 流光青蓝（aurora，默认）：深蓝光晕 + 玻璃胶囊气泡 + 类型色亮边 + 青色焦点；
 * C 清爽亮色（light）：日光白底 + 扁平浅色卡片 + 类型色小色条 + 青绿焦点。
 * <p>
 * 本类只提供视觉资源，不触碰点击、发送、焦点链、录音、连接与同步等任何操作逻辑。
 * 风格是每台设备各自的视觉偏好，随 ChatConfig.KEY_STYLE 落盘且不参与跨设备同步。
 */
public final class ChatStyle {

    public static final String STYLE_PINK = "pink";
    public static final String STYLE_AURORA = "aurora";
    public static final String STYLE_LIGHT = "light";
    public static final String DEFAULT = STYLE_AURORA;

    private static final String[] VALUES = {STYLE_PINK, STYLE_AURORA, STYLE_LIGHT};
    private static final String[] LABELS = {
            "少女粉（方案 A）",
            "流光青蓝（方案 B，默认）",
            "清爽亮色（方案 C）"
    };

    private ChatStyle() {
    }

    public static String current() {
        return ChatConfig.style();
    }

    /** 系统当前是否为亮色配色（暗色/判不准一律按暗色处理，落到方案 B） */
    public static boolean systemLight() {
        try {
            int uiMode = com.fongmi.android.tv.App.get().getResources().getConfiguration().uiMode;
            return (uiMode & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_NO;
        } catch (Throwable e) {
            return false;
        }
    }

    public static String[] values() {
        return VALUES;
    }

    public static String[] labels() {
        return LABELS;
    }

    public static String label(String style) {
        if (STYLE_PINK.equals(style)) return LABELS[0];
        if (STYLE_LIGHT.equals(style)) return LABELS[2];
        return LABELS[1];
    }

    /** 交流设置页（新 UI）专用配色：按当前主题返回一套完整 token，旧 UI 一律不用 */
    public static final class SettingTheme {
        final int board, nav, navSel, card, cardAlt, stroke, pri, muted, accent, accentTx, input, hint, chip, chipTx, off, danger;
        final int radius;
        SettingTheme(int board, int nav, int navSel, int card, int cardAlt, int stroke, int pri,
                     int muted, int accent, int accentTx, int input, int hint, int chip, int chipTx,
                     int off, int danger, int radius) {
            this.board = board; this.nav = nav; this.navSel = navSel; this.card = card;
            this.cardAlt = cardAlt; this.stroke = stroke; this.pri = pri; this.muted = muted;
            this.accent = accent; this.accentTx = accentTx; this.input = input; this.hint = hint;
            this.chip = chip; this.chipTx = chipTx; this.off = off; this.danger = danger;
            this.radius = radius;
        }
    }

    /** 设置页新 UI 的六组分类导航，与 Ardot 设计稿一致；旧 UI 不用 */
    public static final String[] SETTING_SECTIONS = {
            "基础设置", "界面风格", "消息通知", "语音播放", "锁屏与后台", "未读与缓存"
    };

    public static SettingTheme settingTheme() {
        String s = current();
        if (STYLE_PINK.equals(s)) return new SettingTheme(
                Color.parseColor("#FFFFF0F6"), Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFFFE3EF"),
                Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFFFF6FA"), Color.parseColor("#FFF2C9DB"),
                Color.parseColor("#FF5C3548"), Color.parseColor("#FFB07C96"), Color.parseColor("#FFFF7FB0"),
                Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFBD92A8"),
                Color.parseColor("#FFFFF0F6"), Color.parseColor("#FFA96184"), Color.parseColor("#FFE8D3DE"),
                Color.parseColor("#FFD9384C"), 16);
        if (STYLE_LIGHT.equals(s)) return new SettingTheme(
                Color.parseColor("#FFF2F6F9"), Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFDCFCE7"),
                Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFF4F7F9"), Color.parseColor("#FFDCE5EC"),
                Color.parseColor("#FF1E293B"), Color.parseColor("#FF7C8A99"), Color.parseColor("#FF10B981"),
                Color.parseColor("#FFFFFFFF"), Color.parseColor("#FFF8FAFC"), Color.parseColor("#FF94A3B8"),
                Color.parseColor("#FFFFFFFF"), Color.parseColor("#FF475569"), Color.parseColor("#FFCBD5E1"),
                Color.parseColor("#FFD9384C"), 8);
        return new SettingTheme(
                Color.parseColor("#FF0C1622"), Color.parseColor("#FF102132"), Color.parseColor("#FF17394B"),
                Color.parseColor("#FF15293B"), Color.parseColor("#FF1A3A4A"), Color.parseColor("#FF2E5A70"),
                Color.parseColor("#FFEAF4F8"), Color.parseColor("#FF7E95A5"), Color.parseColor("#FF22D3EE"),
                Color.parseColor("#FF08202B"), Color.parseColor("#FF16283A"), Color.parseColor("#FF7E95A5"),
                Color.parseColor("#FF132434"), Color.parseColor("#FF9FD8E8"), Color.parseColor("#FF3A5567"),
                Color.parseColor("#FFFF6B7A"), 18);
    }

    /** 页面底色：B 用深蓝渐变模拟光晕，A/C 用纯色，均不依赖高版本特性 */
    public static Drawable pageBackground() {
        String s = current();
        if (STYLE_PINK.equals(s)) return new ColorDrawable(Color.parseColor("#FFFFF0F6"));
        if (STYLE_LIGHT.equals(s)) return new ColorDrawable(Color.parseColor("#FFF2F6F9"));
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#FF173F50"), Color.parseColor("#FF0A1521")});
        g.setGradientCenter(0.5f, 0.2f);
        return g;
    }

    public static int textPrimary() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FF5C3548");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF1E293B");
        return Color.parseColor("#FFEAF4F8");
    }

    public static int textMuted() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFB07C96");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF7C8A99");
        return Color.parseColor("#FF7E95A5");
    }

    public static int hintColor() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFBD92A8");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF94A3B8");
        return Color.parseColor("#FF7E95A5");
    }

    public static int timeColor() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFC79AB1");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FFA3B1BD");
        return Color.parseColor("#FF6D8A9B");
    }

    public static int nickColor() {
        return textMuted();
    }

    /** 管理员群发昵称标色：三套风格下都保持醒目红色，亮底用更沉稳的深红 */
    public static int adminColor() {
        return STYLE_LIGHT.equals(current()) || STYLE_PINK.equals(current())
                ? Color.parseColor("#FFD93848") : Color.parseColor("#FFFF4444");
    }

    public static int iconFg() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFC96A96");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF64748B");
        return Color.parseColor("#FF9FD8E8");
    }

    /** TV 遥控器焦点描边色 */
    public static int focusStroke() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFFF7FB0");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF10B981");
        return Color.parseColor("#FF22D3EE");
    }

    /** 气泡内语音小喇叭与正文文字的配色 */
    public static int bubbleIconColor() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFC96A96");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF64748B");
        return Color.WHITE;
    }

    /** 语音正在播放时的亮边 */
    public static int playingStroke() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFFF6FA8");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FF10B981");
        return Color.parseColor("#FFBFE8FF");
    }

    public static int inputCornerDp() {
        String s = current();
        if (STYLE_PINK.equals(s)) return 18;
        if (STYLE_LIGHT.equals(s)) return 8;
        return 18;
    }

    public static int iconCornerDp() {
        String s = current();
        if (STYLE_PINK.equals(s)) return 8;
        if (STYLE_LIGHT.equals(s)) return 5;
        return 7;
    }

    /** 输入框 / 图标按钮常态与焦点态的背景，供 ChatActivity 直接 setBackground */
    public static Drawable inputBackground(boolean focused) {
        String s = current();
        int fill, stroke;
        if (STYLE_PINK.equals(s)) {
            fill = Color.parseColor("#FFFFFFFF");
            stroke = Color.parseColor("#FFF2C9DB");
        } else if (STYLE_LIGHT.equals(s)) {
            fill = Color.parseColor("#FFF8FAFC");
            stroke = Color.parseColor("#FFDCE5EC");
        } else {
            fill = Color.parseColor("#FF16283A");
            stroke = Color.parseColor("#339FD8E8");
        }
        return shape(fill, focused ? focusStroke() : stroke, focused ? 2 : 1, inputCornerDp());
    }

    public static Drawable iconBackground(boolean focused) {
        String s = current();
        int fill, stroke;
        if (STYLE_PINK.equals(s)) {
            fill = focused ? Color.parseColor("#FFFFD8E8") : Color.parseColor("#FFFCE0EC");
            stroke = Color.parseColor("#FFF2C9DB");
        } else if (STYLE_LIGHT.equals(s)) {
            fill = focused ? Color.parseColor("#FFDCFCE7") : Color.parseColor("#FFEDF2F6");
            stroke = Color.parseColor("#FFDCE5EC");
        } else {
            fill = focused ? Color.parseColor("#FF1A3A4A") : Color.parseColor("#FF15293B");
            stroke = Color.parseColor("#339FD8E8");
        }
        return shape(fill, focused ? focusStroke() : stroke, focused ? 2 : 1, iconCornerDp());
    }

    /** TV 焦点态的 StateListDrawable：focused / pressed 亮描边，常态按控件类型留底 */
    public static Drawable tvFocusDrawable(boolean input) {
        StateListDrawable sld = new StateListDrawable();
        Drawable focused = input ? inputBackground(true) : iconBackground(true);
        Drawable normal = input ? inputBackground(false) : iconBackground(false);
        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, normal);
        return sld;
    }

    /** 消息气泡的完整视觉参数：填充 / 描边 / 文字 / 图标 / 圆角 / 类型色条 */
    public static final class Bubble {
        final int fill;
        final int stroke;
        final int strokeWidthDp;
        final int textColor;
        final int iconColor;
        final int cornerDp;
        /** 仅「清爽亮色」使用：气泡左侧的类型色小色条，0 表示不显示 */
        final int barColor;

        Bubble(int fill, int stroke, int strokeWidthDp, int textColor, int iconColor, int cornerDp, int barColor) {
            this.fill = fill;
            this.stroke = stroke;
            this.strokeWidthDp = strokeWidthDp;
            this.textColor = textColor;
            this.iconColor = iconColor;
            this.cornerDp = cornerDp;
            this.barColor = barColor;
        }
    }

    /** 按当前风格 + 消息类型算出气泡外观；左右分栏与类型区分逻辑一律沿用 ChatAdapter */
    public static Bubble bubble(String kind, String plain, boolean mine, boolean unplayed) {
        String s = current();
        int bar = typeColor(kind, plain, unplayed);
        if (STYLE_PINK.equals(s)) {
            int fill = pinkFill(kind, plain, unplayed);
            int stroke = pinkStroke(kind, plain, unplayed);
            // 自己发的在马卡龙底色上加一圈同色系深描边，保持左右可辨、不引入新色相
            if (mine) stroke = darken(stroke, 26);
            return new Bubble(fill, stroke, mine ? 2 : 1,
                    Color.parseColor("#FF5C3548"), bubbleIconColor(), 16, 0);
        }
        if (STYLE_LIGHT.equals(s)) {
            return new Bubble(
                    mine ? Color.parseColor("#FFECF9F3") : Color.parseColor("#FFF4F7F9"),
                    mine ? Color.parseColor("#FFBFEBD9") : Color.parseColor("#FFE2E8F0"),
                    1, Color.parseColor("#FF1E293B"), bubbleIconColor(), 8, bar);
        }
        // 默认：流光青蓝 —— 玻璃感类型色填充 + 亮边，自己发的提亮一档（沿用原 lighten 40 口径）
        int base = typeColor(kind, plain, unplayed);
        int fill = mine ? lighten(base, 40) : base;
        fill = (fill & 0x00FFFFFF) | 0xD8000000; // 85% 不透明，留出玻璃通透感
        int edge = lighten(base, 55);
        return new Bubble(fill, edge, mine ? 2 : 1,
                Color.parseColor("#FFEAF4F8"), bubbleIconColor(), 20, 0);
    }

    /** 流光青蓝下的类型色基准（与改版前 ChatAdapter.bubbleColor 完全同源） */
    private static int typeColor(String kind, String plain, boolean unplayed) {
        if ("setting".equals(kind) || ChatAdapter.isCookieShare(plain)) return Color.parseColor("#FF6B4A8A");
        if ("share".equals(kind)) {
            return ChatAdapter.isSeriesShare(plain)
                    ? Color.parseColor("#FF2B7A78") : Color.parseColor("#FF8A5A2B");
        }
        if ("voice".equals(kind)) {
            return Color.parseColor(unplayed ? "#FF3A8FD0" : "#FF2F5D8A");
        }
        if ("file".equals(kind)) return Color.parseColor("#FF8A3F52");
        return Color.parseColor("#FF3A4049");
    }

    private static int pinkFill(String kind, String plain, boolean unplayed) {
        if ("setting".equals(kind) || ChatAdapter.isCookieShare(plain)) return Color.parseColor("#FFEFE0FA");
        if ("share".equals(kind)) {
            return ChatAdapter.isSeriesShare(plain)
                    ? Color.parseColor("#FFF6E4FA") : Color.parseColor("#FFFFE9DC");
        }
        if ("voice".equals(kind)) {
            return Color.parseColor(unplayed ? "#FFF0EAFF" : "#FFE9E6FF");
        }
        if ("file".equals(kind)) return Color.parseColor("#FFFFDFEA");
        return Color.parseColor("#FFFDE4EE");
    }

    private static int pinkStroke(String kind, String plain, boolean unplayed) {
        if ("setting".equals(kind) || ChatAdapter.isCookieShare(plain)) return Color.parseColor("#FFD9B8F0");
        if ("share".equals(kind)) {
            return ChatAdapter.isSeriesShare(plain)
                    ? Color.parseColor("#FFE3B8EE") : Color.parseColor("#FFF7C9B2");
        }
        if ("voice".equals(kind)) {
            return Color.parseColor(unplayed ? "#FFB8A8F8" : "#FFC7C0F5");
        }
        if ("file".equals(kind)) return Color.parseColor("#FFF5AFC9");
        return Color.parseColor("#FFF5BAD3");
    }

    private static int lighten(int color, int delta) {
        return Color.rgb(Math.min(255, Color.red(color) + delta),
                Math.min(255, Color.green(color) + delta),
                Math.min(255, Color.blue(color) + delta));
    }

    private static int darken(int color, int delta) {
        return Color.rgb(Math.max(0, Color.red(color) - delta),
                Math.max(0, Color.green(color) - delta),
                Math.max(0, Color.blue(color) - delta));
    }

    private static GradientDrawable shape(int fill, int stroke, int strokePx, int cornerDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(fill);
        g.setStroke(strokePx, stroke);
        g.setCornerRadius(cornerDp);
        return g;
    }

    /** TV 消息列表项的焦点描边：常态全透明，聚焦时才描主题色边 */
    public static Drawable tvItemFocusDrawable() {
        StateListDrawable sld = new StateListDrawable();
        Drawable focused = shape(focusedChannelFill(), focusStroke(), 2, 10);
        sld.addState(new int[]{android.R.attr.state_focused}, focused);
        sld.addState(new int[]{android.R.attr.state_pressed}, focused);
        sld.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return sld;
    }

    /** TextView 的常态透明 / 焦点描边背景（TV 顶栏频道号用） */
    public static Drawable tvChannelFocusDrawable() {
        StateListDrawable sld = new StateListDrawable();
        sld.addState(new int[]{android.R.attr.state_focused}, shape(focusedChannelFill(), focusStroke(), 2, iconCornerDp()));
        sld.addState(new int[]{android.R.attr.state_pressed}, shape(focusedChannelFill(), focusStroke(), 2, iconCornerDp()));
        sld.addState(new int[]{}, new ColorDrawable(Color.TRANSPARENT));
        return sld;
    }

    private static int focusedChannelFill() {
        String s = current();
        if (STYLE_PINK.equals(s)) return Color.parseColor("#FFFFD8E8");
        if (STYLE_LIGHT.equals(s)) return Color.parseColor("#FFDCFCE7");
        return Color.parseColor("#FF1A3A4A");
    }
}
