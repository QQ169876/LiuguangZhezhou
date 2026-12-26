package com.fongmi.android.tv.chat;

import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.bumptech.glide.Glide;
import com.fongmi.android.tv.R;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 聊天消息列表适配器（纯代码 item，手机/TV 共用）。 */
public class ChatAdapter extends RecyclerView.Adapter<ChatAdapter.VH> {

    public interface OnCardClick {
        void share(ChatMessage m);
        void file(ChatMessage m);
        void setting(ChatMessage m);
    }

    private final List<ChatMessage> items = new ArrayList<>();
    private final OnCardClick click;
    private final Handler main = new Handler(Looper.getMainLooper());

    public ChatAdapter(OnCardClick click) {
        this.click = click;
    }

    /**
     * 时间顺序：先按「是否已拿到服务端 seq」分组，组内再按 ts → seq → id。
     * 自己刚发的消息是本地占位（seq=0、本机时钟），TV 盒子时间常常不准，若直接混按 ts 排，
     * 会插到历史中间甚至最前面，看起来就像内容回滚。统一视为「最新」放末尾，
     * 收到 ack 补上服务端 seq/ts 后自动归位。
     */
    private static final Comparator<ChatMessage> ORDER = (a, b) -> {
        boolean pa = a.seq <= 0;
        boolean pb = b.seq <= 0;
        if (pa != pb) return pa ? 1 : -1;
        int c = Long.compare(a.ts, b.ts);
        if (c != 0) return c;
        c = Long.compare(a.seq, b.seq);
        if (c != 0) return c;
        String x = a.id == null ? "" : a.id;
        String y = b.id == null ? "" : b.id;
        return x.compareTo(y);
    };

    public void set(List<ChatMessage> list) {
        items.clear();
        if (list != null) items.addAll(list);
        Collections.sort(items, ORDER);
        notifyDataSetChanged();
    }

    /**
     * 增量有序合并：按 id 去重，同一条以「信息更全」的版本为准（拿到服务端 seq 的覆盖本地占位），
     * 然后整表按时间重排。历史回包、后台补拉、本地首屏都走这里 —— 只增不减、不整表清空，
     * 因此无论回包先后或是否重复，列表都不会「退回」到旧的那一页。
     * 返回真正新增的条数，供调用方决定是否滚到底。
     */
    public int merge(List<ChatMessage> list) {
        if (list == null || list.isEmpty()) return 0;
        Map<String, ChatMessage> byId = new HashMap<>();
        for (ChatMessage m : items) byId.put(m.id, m);
        int added = 0;
        boolean upgraded = false;
        for (ChatMessage m : list) {
            if (m == null || TextUtils.isEmpty(m.id)) continue;
            ChatMessage old = byId.get(m.id);
            if (old == null) {
                byId.put(m.id, m);
                added++;
            } else if (old.seq <= 0 && m.seq > 0) {
                // 本地占位（自己刚发的）被服务端带 seq 的同 id 版本替换；保留 mine 标记与已解密明文
                m.mine = old.mine || m.mine;
                if (old.plain != null && m.plain == null) m.plain = old.plain;
                byId.put(m.id, m);
                upgraded = true;
            }
        }
        if (added == 0 && !upgraded) return 0;
        items.clear();
        items.addAll(byId.values());
        Collections.sort(items, ORDER);
        notifyDataSetChanged();
        return added;
    }

    /**
     * ack 到达：把本地占位消息（seq=0、本机时间）对齐到服务端 seq/ts。
     * TV 盒子时钟常常不准，若用本机 ts 排序，刚发出的话可能插到历史中间或末尾，看起来像内容回滚。
     */
    public void bindSeq(String id, long seq, long ts) {
        if (TextUtils.isEmpty(id) || seq <= 0) return;
        for (int i = 0; i < items.size(); i++) {
            ChatMessage m = items.get(i);
            if (id.equals(m.id) && m.seq <= 0) {
                m.seq = seq;
                m.ts = ts;
                Collections.sort(items, ORDER);
                notifyDataSetChanged();
                return;
            }
        }
    }

    public void add(ChatMessage m) {
        if (m == null) return;
        // 重连补拉与实时广播可能带同一条消息，按 id 去重，避免列表里出现两次
        for (ChatMessage x : items) if (m.id != null && m.id.equals(x.id)) return;
        items.add(m);
        notifyItemInserted(items.size() - 1);
    }

    /** 发送帧投递失败：把刚插入的本地占位气泡撤掉，返回是否真的移除了 */
    public boolean remove(String id) {
        if (TextUtils.isEmpty(id)) return false;
        boolean removed = false;
        for (int i = items.size() - 1; i >= 0; i--) {
            if (id.equals(items.get(i).id)) {
                items.remove(i);
                notifyItemRemoved(i);
                removed = true;
            }
        }
        return removed;
    }

    /** 更早的一批插到顶部时保持当前可见位置，不整表重建导致跳动 */
    public void addTop(List<ChatMessage> list) {
        Set<String> ids = new HashSet<>();
        for (ChatMessage x : items) ids.add(x.id);
        List<ChatMessage> fresh = new ArrayList<>();
        for (ChatMessage m : list) if (m != null && !ids.contains(m.id)) fresh.add(m);
        if (fresh.isEmpty()) return;
        items.addAll(0, fresh);
        Collections.sort(items, ORDER);
        notifyDataSetChanged();
    }

    public List<ChatMessage> items() {
        return items;
    }

    /** 一条语音播完：只重绘这一条气泡，不整表刷新（滚动位置与 TV 遥控器焦点都不动） */
    public void refreshVoice(String id) {
        if (id == null) return;
        for (int i = 0; i < items.size(); i++) {
            ChatMessage m = items.get(i);
            if (m != null && id.equals(m.id)) { notifyItemChanged(i); return; }
        }
    }

    @NonNull
    @Override
    public VH onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
        View v = LayoutInflater.from(parent.getContext()).inflate(R.layout.item_chat_message, parent, false);
        return new VH(v);
    }

    @Override
    public void onBindViewHolder(@NonNull VH h, int pos) {
        final ChatMessage m = items.get(pos);
        String text = m.getPlain();
        boolean mine = isMine(m, text);
        boolean voice = "voice".equals(m.kind);
        boolean unplayedVoice = voice && ChatConfig.isVoiceUnplayed(m.channel, m.id);
        bindTime(h, pos);
        applyAlign(h, mine, ChatStyle.bubble(m.kind, text, mine, unplayedVoice), voice);
        // 真正出声的语音才亮边（用 playingId 的真实播放态，别在下载/解密中就亮）
        // 手机端没有 TV 焦点高亮，靠这个一眼分清当前条
        if (voice && m.id != null && m.id.equals(com.fongmi.android.tv.chat.ChatVoicePlayer.get().playingId())) {
            android.graphics.drawable.Drawable d = h.bubble.getBackground();
            if (d instanceof GradientDrawable) {
                float density = h.itemView.getResources().getDisplayMetrics().density;
                ((GradientDrawable) d).setStroke(Math.max(2, (int) (2 * density)), ChatStyle.playingStroke());
            }
        }
        // 昵称独立一行，气泡里只放消息正文（马先生 2026-12-02）
        h.nick.setText(nickOf(text, mine));
        // 12-16 管理员群发：服务端发的消息 payload.dev="admin"，昵称「管理员」标红。
        // 复用 ViewHolder 必须显式恢复默认色，否则红色会串到其它条目。
        h.nick.setTextColor(isAdminMessage(text) ? ChatStyle.adminColor() : ChatStyle.nickColor());
        String display;
        if ("share".equals(m.kind)) {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                display = "分享：" + j.optString("title", "");
            } catch (Exception e) {
                display = "[分享]";
            }
        } else if ("setting".equals(m.kind)) {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                String summary = j.optString("summary", "");
                display = "分享了设置：" + j.optString("title", "设置分享码")
                        + (summary.isEmpty() ? "" : "（" + summary + "）") + "（点击导入）";
            } catch (Exception e) {
                display = "[设置分享] 点击导入";
            }
        } else if (voice) {
            // 微信式语音条：圆角胶囊里只放「喇叭 + 时长」，气泡宽度随时长增长（72dp 起步，60 秒封顶约 168dp）
            int dur = voiceSeconds(m, text);
            // 正在播：把时长换成倒计时（小数点后一位）（如 4.328″），一眼看出当前播的是哪条（马先生 2026-12-15）
            int remain = com.fongmi.android.tv.chat.ChatVoicePlayer.get().isPlaying(m)
                    ? com.fongmi.android.tv.chat.ChatVoicePlayer.get().playingRemainMs() : -1;
            display = remain >= 0 ? String.format(java.util.Locale.US, "%.1f\u2033", remain / 1000f)
                    : (dur > 0 ? dur + "\u2033" : "语音");
            bindVoiceIcon(h, mine, unplayedVoice);
            float density = h.itemView.getResources().getDisplayMetrics().density;
            h.bubble.setMinimumWidth((int) ((72 + Math.min(dur, 60) * 1.6f) * density));
        } else if ("file".equals(m.kind)) {
            if (isCookieShare(text)) {
                display = "分享了网盘登录状态（点击直接覆盖本机）";
            } else {
                String fn = m.fileName == null ? "" : m.fileName;
                display = "[" + (ChatMedia.isImage(fn) ? "图片" : ChatMedia.isVideo(fn) ? "视频" : "附件") + "] " + fn
                        + (ChatMedia.isMedia(fn) ? "（点击查看）" : "");
            }
        } else {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                display = j.optString("text", "");
            } catch (Exception e) {
                display = text;
            }
        }
        // 手机端长按文字消息可复制 / 选取 / 全选（马先生 12-16 定，下轮发版）。
        // 用 TextView 原生 textIsSelectable，系统自带「复制/全选/选择」菜单与光标手柄，包体零增量。
        // ⚠️ 马先生 12-16 补充：**只有纯文本消息**才有这套菜单。
        // 分享 / 设置分享码 / 语音 / 附件这几类是「带功能的文字消息」，本来就有点按动作，
        // 长按复制菜单对它们没意义还会抢事件，一律 setTextIsSelectable(false)。
        // TV 端一律关，遥控器没有长按选取语义，且要保留 h.itemView 的焦点高亮。
        boolean textKind = !"share".equals(m.kind) && !"setting".equals(m.kind)
                && !voice && !"file".equals(m.kind);
        h.text.setTextIsSelectable(!com.fongmi.android.tv.utils.Util.isLeanback() && textKind);
        h.text.setText(display);
        h.text.setAlpha(1f);
        bindThumb(h, m);
        if (com.fongmi.android.tv.utils.Util.isLeanback()) {
            // TV 需要焦点高亮，但常态必须是透明：以前用 selector_chat_focus 给每条消息
            // 套了个黑色圆角卡片，把气泡的左右位置与颜色差异全包在同款框里，看着跟手机版不一样。
            h.itemView.setBackground(ChatStyle.tvItemFocusDrawable());
            h.itemView.setFocusable(true);
        }
        h.itemView.setOnClickListener(v -> {
            if (click == null) return;
            if ("share".equals(m.kind)) click.share(m);
            else if ("setting".equals(m.kind)) click.setting(m);
            else if ("file".equals(m.kind) || "voice".equals(m.kind)) click.file(m);
        });
    }

    /**
     * 微信式时间分组：第一条始终显示；同一天内相邻消息间隔不足一小时不重复显示，
     * 达到一小时或跨天时显示。时间标记独立成行并居中，不依附左右气泡。
     */
    private void bindTime(VH h, int pos) {
        ChatMessage m = items.get(pos);
        boolean show = shouldShowTime(pos);
        h.time.setVisibility(show ? View.VISIBLE : View.GONE);
        h.time.setTextColor(ChatStyle.timeColor());
        if (show) h.time.setText(formatTime(m.ts));
    }

    private boolean shouldShowTime(int pos) {
        if (pos <= 0) return true;
        long prev = items.get(pos - 1).ts;
        long curr = items.get(pos).ts;
        if (prev <= 0 || curr <= 0) return true;
        if (!isSameDay(prev, curr)) return true;
        return curr - prev >= 60 * 60 * 1000L;
    }

    private static boolean isSameDay(long a, long b) {
        Calendar ca = Calendar.getInstance();
        Calendar cb = Calendar.getInstance();
        ca.setTimeInMillis(a);
        cb.setTimeInMillis(b);
        return ca.get(Calendar.ERA) == cb.get(Calendar.ERA)
                && ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR);
    }

    /**
     * 消息中间的时间标记：
     * 当天 → HH:mm；昨天 / 前天 → 昨天 HH:mm、前天 HH:mm；
     * 本周内 → 星期X HH:mm；超过本周但 7 天内 → 上周X HH:mm；
     * 超过 7 天 → 沿用原日期格式（同年 M月d日 HH:mm，跨年 yyyy年M月d日 HH:mm）。
     */
    private static String formatTime(long ts) {
        if (ts <= 0) return "";
        long now = System.currentTimeMillis();
        Calendar today = startOfDay(now);
        Calendar day = startOfDay(ts);
        long days = (today.getTimeInMillis() - day.getTimeInMillis()) / (24 * 60 * 60 * 1000L);
        String hm = new SimpleDateFormat("HH:mm", Locale.CHINA).format(new Date(ts));
        String prefix;
        if (days == 0) {
            return hm;
        } else if (days == 1) {
            prefix = "昨天";
        } else if (days == 2) {
            prefix = "前天";
        } else if (days > 0 && days < 7) {
            // 本周内直接说星期几；跨到上一周且还在 7 天内补「上」
            boolean sameWeek = isSameWeek(today, day);
            prefix = (sameWeek ? "" : "上") + weekName(day.get(Calendar.DAY_OF_WEEK));
        } else {
            String pattern = isSameYear(ts) ? "M月d日 HH:mm" : "yyyy年M月d日 HH:mm";
            return new SimpleDateFormat(pattern, Locale.CHINA).format(new Date(ts));
        }
        return prefix + " " + hm;
    }

    private static Calendar startOfDay(long ts) {
        Calendar c = Calendar.getInstance();
        c.setTimeInMillis(ts);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c;
    }

    /** 以周一为一周起点，跟 Calendar 的 DAY_OF_WEEK 对齐（含周数边界）。 */
    private static boolean isSameWeek(Calendar a, Calendar b) {
        Calendar ca = (Calendar) a.clone();
        Calendar cb = (Calendar) b.clone();
        ca.setFirstDayOfWeek(Calendar.MONDAY);
        cb.setFirstDayOfWeek(Calendar.MONDAY);
        ca.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY);
        cb.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY);
        return ca.get(Calendar.ERA) == cb.get(Calendar.ERA)
                && ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR)
                && ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR);
    }

    private static String weekName(int dayOfWeek) {
        switch (dayOfWeek) {
            case Calendar.MONDAY: return "星期一";
            case Calendar.TUESDAY: return "星期二";
            case Calendar.WEDNESDAY: return "星期三";
            case Calendar.THURSDAY: return "星期四";
            case Calendar.FRIDAY: return "星期五";
            case Calendar.SATURDAY: return "星期六";
            case Calendar.SUNDAY:
            default: return "星期日";
        }
    }

    private static boolean isSameYear(long ts) {
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ts);
        return now.get(Calendar.YEAR) == then.get(Calendar.YEAR);
    }

    /** 昵称从各类消息 payload 统一取；老消息 / 解析失败时给个占位，保证「昵称行 + 正文」版式一致 */
    /** 管理员群发消息：服务端构造的 payload.dev 固定为 "admin"（客户端据此把昵称标红） */
    private static boolean isAdminMessage(String plain) {
        if (plain == null || plain.isEmpty()) return false;
        try {
            return "admin".equals(new org.json.JSONObject(plain).optString("dev", ""));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String nickOf(String plain, boolean mine) {
        String nick = "";
        if (plain != null && !plain.isEmpty()) {
            try {
                nick = new org.json.JSONObject(plain).optString("nick", "").trim();
            } catch (Exception ignored) {
            }
        }
        if (nick.length() > 24) nick = nick.substring(0, 24) + "…";
        return nick.isEmpty() ? (mine ? "我" : "匿名") : nick;
    }

    /**
     * 微信式左右分栏：本设备发的靠右（绿色气泡），其他用户消息靠左（深灰气泡）。
     * 本地插入的消息 mine=true；补拉/广播回来的按 payload.dev 比对本机持久化 deviceId，
     * 这样从服务端历史里拉回的自己消息也仍然靠右。
     */
    public static boolean isMine(ChatMessage m, String plain) {
        if (m.mine) return true;
        try {
            String dev = new org.json.JSONObject(plain).optString("dev", "");
            return !dev.isEmpty() && dev.equals(ChatConfig.deviceId());
        } catch (Exception e) {
            return false;
        }
    }

    private static void applyAlign(VH h, boolean mine, ChatStyle.Bubble b, boolean voice) {
        // 昵称行与气泡同侧对齐：自己发的靠右，别人靠左
        h.nick.setGravity(mine ? Gravity.END : Gravity.START);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.bubble.getLayoutParams();
        lp.gravity = (mine ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL;
        h.bubble.setLayoutParams(lp);
        float density = h.itemView.getResources().getDisplayMetrics().density;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(b.fill);
        bg.setStroke(Math.max(1, (int) (b.strokeWidthDp * density)), b.stroke);
        // 语音做成胶囊形圆角条（微信式），其余消息按当前风格的圆角
        bg.setCornerRadius((voice ? 22 : b.cornerDp) * density);
        h.bubble.setBackground(bg);
        h.text.setTextColor(b.textColor);
        // 清爽亮色风格显示左侧类型色小色条，其余风格隐藏
        if (b.barColor != 0) {
            h.typeBar.setVisibility(View.VISIBLE);
            h.typeBar.setBackgroundColor(b.barColor);
        } else {
            h.typeBar.setVisibility(View.GONE);
        }
        // ViewHolder 复用：先清掉上一条语音留下的喇叭图标与最小宽度，避免串到文字/分享消息上
        h.text.setCompoundDrawables(null, null, null, null);
        h.bubble.setMinimumWidth(0);
        // 长文本最多占屏宽 72%，超出换行，避免气泡铺满整行
        int maxW = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * 0.72f);
        h.text.setMaxWidth(maxW);
    }

    /** 语音条里的小喇叭：深色气泡上一律染白；自己发的图标在右、对方在左（与微信一致）。
     *  没听过的喇叭纯白，已听完压到七成白 —— 颜色之外再给一重提示，色弱 / 远距离也分得清。 */
    private static void bindVoiceIcon(VH h, boolean mine, boolean unplayed) {
        android.graphics.drawable.Drawable icon = androidx.core.content.ContextCompat.getDrawable(
                h.itemView.getContext(), R.drawable.ic_chat_voice_bubble);
        if (icon == null) return;
        icon = icon.mutate();
        icon.setColorFilter(ChatStyle.bubbleIconColor(), android.graphics.PorterDuff.Mode.SRC_ATOP);
        icon.setAlpha(unplayed ? 255 : 180);
        float density = h.itemView.getResources().getDisplayMetrics().density;
        int s = (int) (18 * density);
        icon.setBounds(0, 0, s, s);
        if (mine) h.text.setCompoundDrawables(null, null, icon, null);
        else h.text.setCompoundDrawables(icon, null, null, null);
        h.text.setCompoundDrawablePadding((int) (6 * density));
    }

    /**
     * 语音时长：优先读 payload 里的整数 sec（本版起的权威值，来自录音文件真实时长）；
     * 历史消息 / 旧客户端没有该字段，才回退到文件名「语音X秒.m4a」抽数字兼容。
     * 一律只保留整数秒，显示文案与气泡宽度都按这个整数算。
     */
    private static int voiceSeconds(ChatMessage m, String plain) {
        if (plain != null && !plain.isEmpty()) {
            try {
                int sec = new org.json.JSONObject(plain).optInt("sec", 0);
                if (sec > 0 && sec <= 600) return sec;
            } catch (Exception ignored) {
            }
        }
        String digits = (m.fileName == null ? "" : m.fileName).replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return 0;
        try {
            int v = Integer.parseInt(digits);
            return v > 0 && v <= 600 ? v : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /** 登录态附件用 kind=file + payload 标记认（服务端 kind 白名单不收新类型） */
    static boolean isCookieShare(String plain) {
        try {
            return new org.json.JSONObject(plain).optInt(com.fongmi.android.tv.share.CookieShare.FLAG, 0) == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 气泡外观已统一由 ChatStyle.bubble() 按「当前风格 + 消息类型 + 归属 + 语音已听状态」给出 */

    /** 剧集 vs 影视：分享 payload 带 type 优先；旧消息没带就按片名里的季/集/全集等特征认 */
    static boolean isSeriesShare(String plain) {
        try {
            org.json.JSONObject j = new org.json.JSONObject(plain);
            String type = j.optString("type", "");
            if ("series".equals(type)) return true;
            if ("movie".equals(type)) return false;
            String title = j.optString("title", "");
            return title.matches(".*第[0-9一二三四五六七八九十]+[季集].*")
                    || title.contains("全集") || title.contains("合集")
                    || title.contains("系列") || title.contains("连续剧")
                    || title.contains("电视剧");
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 列表里的图片 / 视频缩略图。
     * 明文缓存已在就直接显示；没有就后台下载密文 + 解密（ChatMedia.prepareAsync），
     * 完成后只局部刷新这一条。这样自己发的、别人发的、历史里的媒体都能显示，
     * 且不会在进入页面时一次性把整页附件全拉下来。
     */
    private void bindThumb(VH h, ChatMessage m) {
        // ViewHolder 复用：先整体复位，避免上一条的缩略图 / 播放角标串到文字消息上
        h.media.setVisibility(View.GONE);
        h.play.setVisibility(View.GONE);
        h.thumb.setImageDrawable(null);
        if (!"file".equals(m.kind) || !ChatMedia.isMedia(m.fileName)) return;
        Context ctx = h.itemView.getContext();
        File plain = ChatMedia.plainFile(ctx, m);
        if (plain.exists() && plain.length() > 0) {
            showThumb(h, m, plain);
            return;
        }
        if (ChatMedia.failed(m.fileId)) return; // 服务端已过期 / 下载失败，别在滚动时反复重试
        ChatMedia.prepareAsync(ctx, m, () -> main.post(() -> {
            int pos = h.getAdapterPosition();
            if (pos == RecyclerView.NO_POSITION || pos >= items.size()) return;
            ChatMessage cur = items.get(pos);
            if (cur == m || (m.fileId != null && m.fileId.equals(cur.fileId))) notifyItemChanged(pos);
        }));
    }

    /** 按原始宽高比算出缩略图尺寸后交给 Glide；视频额外叠一个播放角标 */
    private void showThumb(VH h, ChatMessage m, File plain) {
        boolean video = ChatMedia.isVideo(m.fileName);
        int[] wh;
        if (video) {
            // 视频原始宽高由后台 prepare() 算好缓存，主线程绝不碰 MediaMetadataRetriever
            wh = ChatMedia.cachedSize(m.fileId);
            if (wh == null) wh = new int[]{16, 9};
        } else {
            // 图片只读文件头（inJustDecodeBounds），不解码像素 —— 大图也不会卡 UI 线程
            wh = ChatMedia.size(plain, false);
        }
        int[] box = fitSize(h.itemView.getResources().getDisplayMetrics(), wh[0], wh[1]);
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.thumb.getLayoutParams();
        lp.width = box[0];
        lp.height = box[1];
        h.thumb.setLayoutParams(lp);
        h.thumb.setScaleType(video ? ImageView.ScaleType.CENTER_CROP : ImageView.ScaleType.FIT_CENTER);
        h.media.setVisibility(View.VISIBLE);
        h.play.setVisibility(video ? View.VISIBLE : View.GONE);
        try {
            if (video) Glide.with(h.thumb).asBitmap().frame(0).load(Uri.fromFile(plain)).centerCrop().into(h.thumb);
            else Glide.with(h.thumb).load(plain).fitCenter().into(h.thumb);
        } catch (Exception ignored) {
        }
    }

    /**
     * 「科学美观」的缩略图尺寸（马先生 2026-12-02）：始终保持原始宽高比，
     * 最大不超过屏宽 55% / 220dp、屏高 34% / 210dp，最小不低于 88dp × 72dp，
     * 长图、方图、宽幅视频都不会过大撑满气泡，也不会小到看不清。
     */
    private static int[] fitSize(DisplayMetrics dm, int w, int h) {
        float d = dm.density;
        int maxW = (int) Math.min(dm.widthPixels * 0.55f, 220 * d);
        int maxH = (int) Math.min(dm.heightPixels * 0.34f, 210 * d);
        int minW = (int) (88 * d);
        int minH = (int) (72 * d);
        if (w <= 0 || h <= 0) {
            w = 4;
            h = 3;
        }
        float s = Math.min(maxW / (float) w, maxH / (float) h);
        int tw = Math.max(1, Math.round(w * s));
        int th = Math.max(1, Math.round(h * s));
        if (tw < minW) {
            float k = minW / (float) tw;
            tw = Math.round(tw * k);
            th = Math.round(th * k);
        }
        if (th < minH) {
            float k = minH / (float) th;
            tw = Math.round(tw * k);
            th = Math.round(th * k);
        }
        // 放大兜底后再夹一次上限，极窄 / 极扁的图也不会突破最大边界
        float k = Math.min(1f, Math.min(maxW / (float) tw, maxH / (float) th));
        return new int[]{Math.max(1, Math.round(tw * k)), Math.max(1, Math.round(th * k))};
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView time;
        final TextView nick;
        final View typeBar;
        final LinearLayout bubble;
        final TextView text;
        final FrameLayout media;
        final ImageView thumb;
        final ImageView play;

        VH(View v) {
            super(v);
            time = v.findViewById(R.id.chatTime);
            nick = v.findViewById(R.id.chatNick);
            typeBar = v.findViewById(R.id.chatTypeBar);
            bubble = v.findViewById(R.id.chatBubble);
            text = v.findViewById(R.id.chatText);
            media = v.findViewById(R.id.chatMedia);
            thumb = v.findViewById(R.id.chatThumb);
            play = v.findViewById(R.id.chatPlay);
        }
    }
}
