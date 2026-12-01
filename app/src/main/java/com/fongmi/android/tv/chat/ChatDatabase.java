package com.fongmi.android.tv.chat;

import androidx.room.Database;
import androidx.room.Room;
import androidx.room.RoomDatabase;

import com.fongmi.android.tv.App;

/** 聊天独立库，与 AppDatabase 隔离：升级/清缓存不影响用户观看历史。 */
@Database(entities = {ChatMessage.class}, version = 1, exportSchema = false)
public abstract class ChatDatabase extends RoomDatabase {

    private static volatile ChatDatabase instance;

    public static synchronized ChatDatabase get() {
        if (instance == null) {
            instance = Room.databaseBuilder(App.get(), ChatDatabase.class, "chat.db")
                    .allowMainThreadQueries().build();
        }
        return instance;
    }

    public abstract ChatDao dao();
}
