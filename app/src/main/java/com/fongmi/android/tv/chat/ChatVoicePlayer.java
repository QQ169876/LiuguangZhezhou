package com.fongmi.android.tv.chat;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.widget.Toast;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.DebugLog;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * 语音播放器（全局单例，App 级 context，不依赖任何 Activity）。
 *
 * 两处共用这一份播放逻辑：
 *  ① 交流页点击语音消息手动播放 —— 永远可播，不受任何自动播放开关限制；
 *  ② 自动播放语音：ChatClient 只调 ChatConfig.shouldAutoPlayVoice() 一个入口，由
 *     「自动播放语音消息」总开关（任何状态都播）与「全屏观影时不自动播放语音消息」例外共同决定。
 *
 * 语音附件是端到端密文：本地已缓存就直接用（本地缓存统一 7 天过期，到期由 ChatLimits.cleanExpired 删除，
 * 播放时不重复做时间判断）；本地没有才走 ChatClient.download 向服务端拉取。
 * 服务端语音按 TTL 只保留有限时长，过期且本地无缓存时给出提示。
 * 文件 IO 全在后台线程，MediaPlayer 只在主线程操作。同一时刻只播一条，新播放会顶掉旧的。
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

    /** 播放一条语音消息（可从任意线程调用）。本地有缓存就直接播，不再做时间过期判断。 */
    public void play(ChatMessage m) {
        if (m == null || TextUtils.isEmpty(m.fileId) || TextUtils.isEmpty(m.channel)) return;
        final String channel = m.channel;
        final String fileId = m.fileId;
        new Thread(() -> {
            File cipher = ChatLimits.file(fileId);
            // 客户端本地缓存统一 7 天过期，播放时不重复做时间判断：有文件就直接播，
            // 到期被清理 / 新设备 / 清过缓存才去服务端取（服务端语音另有 24 小时 TTL）。
            if (!cipher.exists() || cipher.length() == 0) {
                DebugLog.d("Chat", "语音本地无缓存，尝试下载 fileId=" + fileId);
                if (!ChatClient.get().download(channel, fileId, cipher)) {
                    DebugLog.d("Chat", "语音下载失败（服务端可能已按 TTL 清理）fileId=" + fileId);
                    main.post(() -> Toast.makeText(App.get(), "该语音已超过服务端保留时长，且本地无缓存", Toast.LENGTH_SHORT).show());
                    return;
                }
            }
            String path = decode(channel, fileId, cipher);
            if (path != null) main.post(() -> start(path));
            else main.post(() -> Toast.makeText(App.get(), "语音解码失败", Toast.LENGTH_SHORT).show());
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

    /**
     * 手动「清除交流模块缓存」：先停掉正在播的语音，再删掉解密出来的 .m4a 明文临时文件。
     * 语音密文在 ChatLimits.dir() 由 ChatManager.clearCache() 统一删，这里只管 cacheDir 下
     * 「32 位 fileId + .m4a」这类明文，避免误删其它模块放在 cacheDir 的音频。返回删除数量。
     */
    public static int clearDecoded(Context ctx) {
        get().stop();
        return deleteDecodedFiles(ctx, null);
    }

    /** 按频道清理：只删该频道引用到的语音明文临时文件，其它频道正在听的不动 */
    public static int deleteDecoded(Context ctx, java.util.Collection<String> ids) {
        return deleteDecodedFiles(ctx, ids);
    }

    /** ids 为 null 表示全部删除 */
    private static int deleteDecodedFiles(Context ctx, java.util.Collection<String> ids) {
        File[] files = ctx.getApplicationContext().getCacheDir().listFiles();
        if (files == null) return 0;
        java.util.Set<String> idSet = ids == null ? null : new java.util.HashSet<>(ids);
        int n = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            if (name.length() != 36 || !name.endsWith(".m4a")) continue;
            String id = name.substring(0, 32);
            if (!id.matches("[0-9a-fA-F]{32}")) continue;
            if (idSet != null && !idSet.contains(id)) continue;
            if (f.delete()) n++;
        }
        return n;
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
