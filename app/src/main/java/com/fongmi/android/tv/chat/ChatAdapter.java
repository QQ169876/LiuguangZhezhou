package com.fongmi.android.tv.chat;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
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
import java.util.ArrayList;
import java.util.List;

/** 聊天消息列表适配器（纯代码 item，手机/TV 共用）。 */
public class ChatAdapter extends RecyclerView.Adapter<ChatAdapter.VH> {

    public interface OnCardClick {
        void share(ChatMessage m);
        void file(ChatMessage m);
        void setting(ChatMessage m);
    }

    private final List<ChatMessage> items = new ArrayList<>();
    private final OnCardClick click;

    public ChatAdapter(OnCardClick click) {
        this.click = click;
    }

    public void set(List<ChatMessage> list) {
        items.clear();
        items.addAll(list);
        notifyDataSetChanged();
    }

    public void add(ChatMessage m) {
        if (m == null) return;
        // 重连补拉与实时广播可能带同一条消息，按 id 去重，避免列表里出现两次
        for (ChatMessage x : items) if (m.id != null && m.id.equals(x.id)) return;
        items.add(m);
        notifyItemInserted(items.size() - 1);
    }

    public void addTop(List<ChatMessage> list) {
        items.addAll(0, list);
        // 局部刷新：更早的一批插到顶部时保持当前可见位置，不整表重建导致跳动
        notifyItemRangeInserted(0, list.size());
    }

    public List<ChatMessage> items() {
        return items;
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
        applyAlign(h, mine);
        String display;
        if ("share".equals(m.kind)) {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                display = "[" + j.optString("nick", "") + "] 分享：" + j.optString("title", "");
            } catch (Exception e) {
                display = "[分享]";
            }
        } else if ("setting".equals(m.kind)) {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                String summary = j.optString("summary", "");
                display = "[" + j.optString("nick", "") + "] 分享了设置：" + j.optString("title", "设置分享码")
                        + (summary.isEmpty() ? "" : "（" + summary + "）") + "（点击导入）";
            } catch (Exception e) {
                display = "[设置分享] 点击导入";
            }
        } else if ("voice".equals(m.kind)) {
            String fn = m.fileName == null ? "" : m.fileName;
            String dur = fn.replaceAll("[^0-9]", "");
            display = (mine ? "我" : "") + " [语音" + (dur.isEmpty() ? "" : " " + dur + "秒") + "] 点击播放";
        } else if ("file".equals(m.kind)) {
            String fn = m.fileName == null ? "" : m.fileName;
            display = (mine ? "我" : "") + " [" + (isImage(fn) ? "图片" : isVideo(fn) ? "视频" : "附件") + "] " + fn
                    + (isMedia(fn) ? "（点击查看完整）" : "");
        } else {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                display = "[" + j.optString("nick", "") + "] " + j.optString("text", "");
            } catch (Exception e) {
                display = text;
            }
        }
        h.text.setText(display);
        h.text.setAlpha(1f);
        bindThumb(h, m);
        if (com.fongmi.android.tv.utils.Util.isLeanback()) {
            h.itemView.setBackgroundResource(R.drawable.selector_chat_focus);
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
     * 微信式左右分栏：本设备发的靠右（绿色气泡），其他用户消息靠左（深灰气泡）。
     * 本地插入的消息 mine=true；补拉/广播回来的按 payload.dev 比对本机持久化 deviceId，
     * 这样从服务端历史里拉回的自己消息也仍然靠右。
     */
    private static boolean isMine(ChatMessage m, String plain) {
        if (m.mine) return true;
        try {
            String dev = new org.json.JSONObject(plain).optString("dev", "");
            return !dev.isEmpty() && dev.equals(ChatConfig.deviceId());
        } catch (Exception e) {
            return false;
        }
    }

    private static void applyAlign(VH h, boolean mine) {
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) h.bubble.getLayoutParams();
        lp.gravity = (mine ? Gravity.END : Gravity.START) | Gravity.CENTER_VERTICAL;
        h.bubble.setLayoutParams(lp);
        float density = h.itemView.getResources().getDisplayMetrics().density;
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(mine ? Color.parseColor("#FF2F7A5B") : Color.parseColor("#FF3A4049"));
        bg.setCornerRadius(12 * density);
        h.bubble.setBackground(bg);
        h.text.setTextColor(Color.WHITE);
        // 长文本最多占屏宽 72%，超出换行，避免气泡铺满整行
        int maxW = (int) (h.itemView.getResources().getDisplayMetrics().widthPixels * 0.72f);
        h.text.setMaxWidth(maxW);
    }

    /** 媒体附件显示缩略图：本地缓存解密后交给 Glide；没有缓存时先不显示，点开时再下载 */
    private void bindThumb(VH h, ChatMessage m) {
        h.thumb.setVisibility(View.GONE);
        h.thumb.setImageDrawable(null);
        if (!"file".equals(m.kind)) return;
        String name = m.fileName == null ? "" : m.fileName.toLowerCase();
        if (!isImage(name) && !isVideo(name)) return;
        File cipher = ChatLimits.file(m.fileId);
        if (!cipher.exists() || cipher.length() <= 12) return;
        byte[] plain;
        try {
            byte[] all = new byte[(int) cipher.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(cipher);
            int n = 0, k;
            while ((k = in.read(all, n, all.length - n)) != -1) n += k;
            in.close();
            plain = ChatCrypto.decryptBytes(m.channel, java.util.Arrays.copyOf(all, n));
        } catch (Exception e) {
            return;
        }
        if (plain.length == 0) return;
        File out = new File(ChatLimits.dir(), "thumb_" + m.fileId + (isImage(name) ? ".img" : ".mp4"));
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(out);
            fos.write(plain);
            fos.close();
        } catch (Exception e) {
            return;
        }
        h.thumb.setVisibility(View.VISIBLE);
        if (isImage(name)) {
            try {
                Bitmap bm = BitmapFactory.decodeFile(out.getAbsolutePath());
                if (bm != null) h.thumb.setImageBitmap(bm);
                else Glide.with(h.thumb).load(out).centerCrop().into(h.thumb);
            } catch (Exception ignored) {
            }
        } else {
            try {
                Glide.with(h.thumb).asBitmap().frame(0).load(Uri.fromFile(out)).centerCrop().into(h.thumb);
            } catch (Exception ignored) {
            }
        }
    }

    private static boolean isMedia(String name) {
        return isImage(name) || isVideo(name);
    }

    private static boolean isImage(String name) {
        return name != null && (name.endsWith(".png") || name.endsWith(".jpg") || name.endsWith(".jpeg")
                || name.endsWith(".gif") || name.endsWith(".webp"));
    }

    private static boolean isVideo(String name) {
        return name != null && (name.endsWith(".mp4") || name.endsWith(".webm") || name.endsWith(".mkv"));
    }

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final LinearLayout bubble;
        final TextView text;
        final ImageView thumb;

        VH(View v) {
            super(v);
            bubble = v.findViewById(R.id.chatBubble);
            text = v.findViewById(R.id.chatText);
            thumb = v.findViewById(R.id.chatThumb);
        }
    }
}
