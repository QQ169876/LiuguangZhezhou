package com.fongmi.android.tv.chat;

import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;

import com.fongmi.android.tv.App;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 语音播放器（全局单例，App 级 context，不依赖任何 Activity）。
 *
 * 两处共用这一份播放逻辑：
 *  ① 交流页点击语音消息手动播放；
 *  ② 「自动播放语音」开关打开时，ChatClient 收到新语音消息自动播放（含播放页浮层场景）。
 *
 * 语音附件是端到端密文：先确保本地密文文件在（没有/过期就走 ChatClient.download 拉取），
 * 再解密成 .m4a 临时文件交给 MediaPlayer。文件 IO 全在后台线程，MediaPlayer 只在主线程操作。
 * 同一时刻只播一条，新播放会顶掉旧的。
 */
public class ChatVoicePlayer {

    private static final ChatVoicePlayer INSTANCE = new ChatVoicePlayer();
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaPlayer player;

    public static ChatVoicePlayer get() {
        return INSTANCE;
    }

    private ChatVoicePlayer() {
    }

    /** 播放一条语音消息（可从任意线程调用）。文件缺失/过期会自动下载后再播。 */
    public void play(ChatMessage m) {
        if (m == null || TextUtils.isEmpty(m.fileId) || TextUtils.isEmpty(m.channel)) return;
        final String channel = m.channel;
        final String fileId = m.fileId;
        new Thread(() -> {
            File cipher = ChatLimits.file(fileId);
            boolean valid = cipher.exists()
                    && System.currentTimeMillis() - cipher.lastModified() <= 7L * 24 * 60 * 60 * 1000;
            if (!valid && !ChatClient.get().download(channel, fileId, cipher)) return;
            String path = decode(channel, fileId, cipher);
            if (path != null) main.post(() -> start(path));
        }, "chat-voice").start();
    }

    /** 后台线程：读密文 → 解密 → 写 .m4a 临时文件，返回可播放路径 */
    private String decode(String channel, String fileId, File cipher) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            FileInputStream fis = new FileInputStream(cipher);
            byte[] buf = new byte[8192];
            int k;
            while ((k = fis.read(buf)) != -1) bos.write(buf, 0, k);
            fis.close();
            byte[] plain = ChatCrypto.decryptBytes(channel, bos.toByteArray());
            if (plain == null || plain.length == 0) return null;
            File out = new File(App.get().getCacheDir(), fileId + ".m4a");
            FileOutputStream fos = new FileOutputStream(out);
            fos.write(plain);
            fos.close();
            return out.getAbsolutePath();
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 主线程：MediaPlayer 只在这里创建/播放 */
    private void start(String path) {
        release();
        try {
            player = new MediaPlayer();
            player.setDataSource(path);
            player.setOnCompletionListener(mp -> {
                if (player == mp) release();
            });
            player.setOnPreparedListener(MediaPlayer::start);
            player.prepareAsync();
        } catch (Exception e) {
            release();
        }
    }

    /** 停止并释放当前播放 */
    public void stop() {
        main.post(this::release);
    }

    private void release() {
        if (player != null) {
            try {
                player.release();
            } catch (Exception ignored) {
            }
            player = null;
        }
    }
}
