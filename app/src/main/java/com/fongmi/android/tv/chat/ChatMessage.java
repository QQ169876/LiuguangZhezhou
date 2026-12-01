package com.fongmi.android.tv.chat;

import androidx.annotation.NonNull;
import androidx.room.Entity;
import androidx.room.PrimaryKey;

/** 本地聊天记录。cipher 为端到端密文，明文不落库。 */
@Entity(tableName = "chat_message")
public class ChatMessage {

    @PrimaryKey
    @NonNull
    public String id = "";
    public String room;
    public String channel;
    public long seq;
    public long ts;
    public String kind;      // text / share / setting / voice / file
    public String cipher;
    public String fileId;
    public String fileName;
    public String fileCat;
    public long fileSize;
    public boolean mine;
    public boolean read;

    /** 解密后的显示文本；不落库，运行时填充 */
    public transient String plain;

    public static ChatMessage create() {
        ChatMessage m = new ChatMessage();
        m.kind = "text";
        m.ts = System.currentTimeMillis();
        return m;
    }

    public String getPlain() {
        if (plain == null) plain = ChatCrypto.decrypt(channel, cipher);
        return plain == null ? "" : plain;
    }
}
