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
        items.add(m);
        notifyItemInserted(items.size() - 1);
    }

    public void addTop(List<ChatMessage> list) {
        items.addAll(0, list);
        notifyDataSetChanged();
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
        } else if ("file".equals(m.kind) || "voice".equals(m.kind)) {
            display = (m.mine ? "我" : "") + ("voice".equals(m.kind) ? " [语音] " : " [附件] ") + (m.fileName == null ? "" : m.fileName);
        } else {
            try {
                org.json.JSONObject j = new org.json.JSONObject(text);
                display = "[" + j.optString("nick", "") + "] " + j.optString("text", "");
            } catch (Exception e) {
                display = text;
            }
        }
        h.text.setText(display);
        h.text.setAlpha(m.kind.equals("share") || m.kind.equals("file") || m.kind.equals("voice") ? 1f : 1f);
        h.itemView.setOnClickListener(v -> {
            if (click == null) return;
            if ("share".equals(m.kind)) click.share(m);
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
