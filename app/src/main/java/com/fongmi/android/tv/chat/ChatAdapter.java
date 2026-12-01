package com.fongmi.android.tv.chat;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.recyclerview.widget.RecyclerView;

import com.fongmi.android.tv.R;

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
                display = "[" + j.optString("nick", "") + "] 分享了设置：" + j.optString("title", "") + "（点击导入）";
            } catch (Exception e) {
                display = "[设置分享] 点击导入";
            }
        } else if ("voice".equals(m.kind)) {
            String fn = m.fileName == null ? "" : m.fileName;
            String dur = fn.replaceAll("[^0-9]", "");
            display = (m.mine ? "我" : "") + " [语音" + (dur.isEmpty() ? "" : " " + dur + "秒") + "] 点击播放";
        } else if ("file".equals(m.kind)) {
            display = (m.mine ? "我" : "") + " [附件] " + (m.fileName == null ? "" : m.fileName);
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

    @Override
    public int getItemCount() {
        return items.size();
    }

    static class VH extends RecyclerView.ViewHolder {
        final TextView text;

        VH(View v) {
            super(v);
            text = v.findViewById(R.id.chatText);
        }
    }
}
