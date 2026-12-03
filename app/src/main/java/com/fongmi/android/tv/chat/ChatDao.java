package com.fongmi.android.tv.chat;

import androidx.room.Dao;
import androidx.room.Insert;
import androidx.room.OnConflictStrategy;
import androidx.room.Query;

import java.util.List;

@Dao
public interface ChatDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insert(ChatMessage message);

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    void insert(List<ChatMessage> messages);

    @Query("SELECT * FROM chat_message WHERE room = :room ORDER BY seq DESC LIMIT :limit OFFSET :offset")
    List<ChatMessage> list(String room, int limit, int offset);

    /** 首屏用：按时间取最近一页（含本地自发、尚未拿到服务端 seq 的消息），页面再反转成升序 */
    @Query("SELECT * FROM chat_message WHERE room = :room ORDER BY ts DESC, seq DESC, id DESC LIMIT :limit")
    List<ChatMessage> latest(String room, int limit);

    /** 自己发的消息收到 ack 后补上服务端 seq/ts，让本地占位与服务端历史彻底对齐、不再重复 */
    @Query("UPDATE chat_message SET seq = :seq, ts = :ts WHERE id = :id")
    void bindSeq(String id, long seq, long ts);

    @Query("SELECT * FROM chat_message WHERE id = :id")
    ChatMessage find(String id);

    /** 发送帧投递失败时删掉刚插入的本地占位，避免留下谁都收不到的幽灵消息 */
    @Query("DELETE FROM chat_message WHERE id = :id")
    void delete(String id);

    /** 按频道清理附件时用：取出该房间所有消息引用的附件 id，避免误删其它频道的密文缓存 */
    @Query("SELECT fileId FROM chat_message WHERE room = :room AND fileId IS NOT NULL AND fileId != ''")
    List<String> fileIds(String room);

    @Query("SELECT COUNT(*) FROM chat_message WHERE room = :room AND read = 0")
    int unread(String room);

    @Query("UPDATE chat_message SET read = 1 WHERE room = :room")
    void markRead(String room);

    @Query("DELETE FROM chat_message")
    void clear();

    @Query("DELETE FROM chat_message WHERE room = :room")
    void clear(String room);

    @Query("SELECT COUNT(*) FROM chat_message")
    int count();
}
