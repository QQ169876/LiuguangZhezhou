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

    @Query("SELECT * FROM chat_message WHERE id = :id")
    ChatMessage find(String id);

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
