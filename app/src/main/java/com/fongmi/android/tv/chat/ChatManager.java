package com.fongmi.android.tv.chat;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.Uri;
import android.os.Build;
import android.text.TextUtils;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.setting.LowSpec;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import org.json.JSONObject;

/** 交流模块统一入口。 */
public class ChatManager {

    private static final ChatManager INSTANCE = new ChatManager();
    private volatile boolean watching;

    public static ChatManager get() {
        return INSTANCE;
    }

    public void init() {
        if (!LowSpec.chat()) return;
        ChatClient.get().start();
        // 清理放后台：7 天前本地附件（含语音）统一删除，TV 盒子存储有限；不占启动主线程
        new Thread(() -> {
            try {
                int n = ChatLimits.cleanExpired();
                int p = ChatMedia.cleanExpired(App.get());
                if (n > 0 || p > 0) com.fongmi.android.tv.utils.DebugLog.d("Chat",
                        "清理 7 天前本地附件 " + n + " 个（含语音）、媒体明文缓存 " + p + " 个");
            } catch (Throwable ignored) {
            }
        }, "chat-clean").start();
        watchNetwork();
    }

    /** 开机时网络常常还没通、或盒子切网导致 WS 假死：网络一可用就立即重连并补拉 */
    private void watchNetwork() {
        if (watching) return; // 低配置开关来回切时别重复注册网络回调
        watching = true;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return; // 低版本靠页面 onResume 兜
        try {
            ConnectivityManager cm = (ConnectivityManager) App.get().getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "网络可用 → 重连并补拉");
                    ChatClient.get().ensureConnected();
                    ChatClient.get().refreshAll();
                }

                @Override
                public void onLost(Network network) {
                    com.fongmi.android.tv.utils.DebugLog.d("Chat", "网络断开");
                }
            });
        } catch (Throwable ignored) {
        }
    }

    public void destroy() {
        ChatClient.get().stop();
    }

    /** 发送纯文字 */
    public void sendText(String channel, String text) {
        if (!LowSpec.chat()) return;
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(text)) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("text", text.trim());
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            sendLocal(channel, "text", payload.toString(), null, id);
            ChatClient.get().sendMessage(channel, "text", payload.toString(), null, id);
        } catch (Exception ignored) {
        }
    }

    /**
     * 自己发的消息服务端不回传，本地先插一条。
     * id 必须与发给服务端的那一条一致：以前两边各生成一个随机 id，重连补拉历史时
     * 同一句话会以两个 id 各显示一次，反复进出交流页就会看到「内容回滚 / 重复」。
     */
    private void sendLocal(String channel, String kind, String payload, ChatLimits.FileInfo file, String id) {
        ChatMessage m = ChatMessage.create();
        m.id = id;
        m.room = ChatCrypto.room(channel);
        m.channel = channel;
        m.kind = kind;
        m.cipher = ChatCrypto.encrypt(channel, payload);
        m.mine = true;
        m.read = true;
        if (file != null) {
            m.fileId = file.id;
            m.fileName = file.name;
            m.fileCat = file.cat;
            m.fileSize = file.size;
        }
        ChatDatabase.get().dao().insert(m);
        ChatEvent.message(m);
    }

    /** TV 播放页分享：海报 + 片名 */
    public void share(String channel, String title, String pic) {
        if (!LowSpec.chat()) return;
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(title)) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("title", clean(title));
            payload.put("pic", pic == null ? "" : pic);
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            sendLocal(channel, "share", payload.toString(), null, id);
            ChatClient.get().sendMessage(channel, "share", payload.toString(), null, id);
        } catch (Exception ignored) {
        }
    }

    /**
     * 设置分享码走交流通道（马先生 2026-12-02）：kind=setting，卡片里带加密分享码，
     * 对方点一下就弹风险确认 → 合并/覆盖 → 去重导入。码本身已 AES-GCM 加密，服务端只见到密文。
     * summary 是「点播源、收藏…」的内容摘要，让接收方在卡片上就能看到带了什么（约定 2026-12-02 补完）。
     */
    public void sendSettingShare(String channel, String title, String code) {
        if (!LowSpec.chat()) return;
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(code)) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("title", clean(title));
            payload.put("code", code);
            com.fongmi.android.tv.share.ShareCode.Payload p = com.fongmi.android.tv.share.ShareCode.decode(code);
            payload.put("summary", p == null ? "内容无法预览（分享码可能已损坏）" : clean(p.summary()));
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            sendLocal(channel, "setting", payload.toString(), null, id);
            ChatClient.get().sendMessage(channel, "setting", payload.toString(), null, id);
        } catch (Exception ignored) {
        }
    }

    /** 一次发送的结果：不含明文，只带失败码与限额，供 UI 给出准确提示 */
    public static class SendResult {
        public boolean ok = false;
        public String code = "";
        public long limit = 0;
    }

    private static volatile SendResult lastResult = new SendResult();

    /** 最近一次附件/语音发送的结果（UI 弹提示用） */
    public static SendResult lastResult() {
        return lastResult;
    }

    private static void record(boolean ok, String code, long limit) {
        SendResult r = new SendResult();
        r.ok = ok;
        r.code = code == null ? "" : code;
        r.limit = limit;
        lastResult = r;
    }

    /** 名称清洗：去控制字符、限长 100 */
    public static String clean(String s) {
        if (s == null) return "";
        String r = s.replaceAll("[\\x00-\\x1f\\x7f]", "").trim();
        return r.length() > 100 ? r.substring(0, 100) : r;
    }

    /** 发送语音（文件选择器旧路径）：先加密后上传，再发消息 */
    public boolean sendVoice(String channel, Uri uri) {
        if (!LowSpec.chat()) return false;
        return sendFile(channel, uri, "voice", "m4a");
    }

    /**
     * 按住说话录完直发：从已录制的文件读取字节，加密上传后发语音消息。
     * 时长以 payload 里的整数 sec 为准；fileName 仍带「语音N秒」只为兼容旧客户端显示。
     */
    public boolean sendVoiceFile(String channel, File file, int seconds) {
        if (!LowSpec.chat()) return false;
        if (TextUtils.isEmpty(channel) || file == null || !file.exists()) return false;
        try {
            byte[] plain;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();
            plain = bos.toByteArray();
            if (plain.length == 0) return false;

            int limit = ChatClient.get().limitOf("media");
            if (plain.length > limit) {
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音超限额 " + plain.length + ">" + limit);
                record(false, "TOO_LARGE", limit);
                return false;
            }

            byte[] head = new byte[Math.min(8, plain.length)];
            System.arraycopy(plain, 0, head, 0, head.length);
            int sec = Math.max(1, seconds); // 全链路只保留整数秒
            String name = "语音" + sec + "秒.m4a";
            ChatLimits.FileInfo info = ChatLimits.FileInfo.create(name, plain.length, ChatCrypto.magic(head));
            byte[] cipherBytes = ChatCrypto.encryptBytes(channel, plain);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音上传 明文=" + plain.length + "B 密文=" + cipherBytes.length + "B cat=" + info.cat + " magic=" + info.magic);
            ChatClient.UploadResult up = ChatClient.get().uploadChecked(channel, info, cipherBytes);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音上传结果 ok=" + up.ok + " code=" + up.code + " limit=" + up.limit);
            if (!up.ok) {
                record(false, up.code, up.limit);
                return false;
            }
            // 上传成功就把密文写进本地缓存：自己发的图片/视频立刻能出缩略图、点开秒播，
            // 不必再向服务端回拉自己的附件（马先生 2026-12-02「发送的图片不显示」根因之一）
            cacheCipher(info.id, cipherBytes);

            JSONObject payload = new JSONObject();
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            payload.put("fileId", info.id);
            payload.put("fileName", info.name);
            payload.put("sec", sec); // 权威时长（整数秒），接收端不再靠文件名猜
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            sendLocal(channel, "voice", payload.toString(), info, id);
            ChatClient.get().sendMessage(channel, "voice", payload.toString(), info, id);
            record(true, "", 0);
            return true;
        } catch (Exception e) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音发送异常：" + e);
            record(false, "EXCEPTION", 0);
            return false;
        }
    }

    /** 发送附件：先加密后上传，再发消息 */
    public boolean sendFile(String channel, Uri uri, String kind, String forceExt) {
        if (!LowSpec.chat()) return false;
        if (TextUtils.isEmpty(channel) || uri == null) return false;
        try {
            String name = forceExt != null ? "voice." + forceExt : fileName(uri);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            InputStream in = App.get().getContentResolver().openInputStream(uri);
            if (in == null) return false;
            int total = 0;
            String cat = ChatLimits.categoryOf(name);
            int limit = ChatClient.get().limitOf(cat);
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    in.close();
                    record(false, "TOO_LARGE", limit);
                    return false;
                }
                bos.write(buf, 0, n);
            }
            in.close();
            byte[] plain = bos.toByteArray();
            byte[] head = new byte[Math.min(8, plain.length)];
            System.arraycopy(plain, 0, head, 0, head.length);

            ChatLimits.FileInfo info = ChatLimits.FileInfo.create(name, plain.length, ChatCrypto.magic(head));
            byte[] cipherBytes = ChatCrypto.encryptBytes(channel, plain);
            ChatClient.UploadResult up = ChatClient.get().uploadChecked(channel, info, cipherBytes);
            if (!up.ok) {
                record(false, up.code, up.limit);
                return false;
            }
            cacheCipher(info.id, cipherBytes);

            JSONObject payload = new JSONObject();
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            payload.put("fileId", info.id);
            payload.put("fileName", info.name);
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            sendLocal(channel, kind, payload.toString(), info, id);
            ChatClient.get().sendMessage(channel, kind, payload.toString(), info, id);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "附件发送完成 kind=" + kind + " magic=" + info.magic);
            record(true, "", 0);
            return true;
        } catch (Exception e) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "附件发送异常：" + e);
            record(false, "EXCEPTION", 0);
            return false;
        }
    }

    /** 把已上传的密文留一份本地缓存，供缩略图 / 内置播放器解密使用（IO 失败不影响发送成功） */
    private void cacheCipher(String fileId, byte[] cipher) {
        try {
            File f = ChatLimits.file(fileId);
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            fos.write(cipher);
            fos.close();
        } catch (Exception e) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "附件本地缓存写入失败：" + e);
        }
    }

    private String fileName(Uri uri) {
        String name = null;
        try {
            android.database.Cursor c = App.get().getContentResolver().query(uri, null, null, null, null);
            if (c != null) {
                int idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                if (c.moveToFirst() && idx >= 0) name = c.getString(idx);
                c.close();
            }
        } catch (Exception ignored) {
        }
        if (TextUtils.isEmpty(name)) name = "file-" + System.currentTimeMillis();
        return ChatManager.clean(name);
    }

    /** 清理缓存：本地聊天库 + 附件 */
    public void clearCache() {
        if (!LowSpec.chat()) return;
        ChatDatabase.get().dao().clear();
        File[] files = ChatLimits.dir().listFiles();
        if (files != null) for (File f : files) if (f.isFile()) f.delete();
    }

    public int unread() {
        if (!LowSpec.chat()) return 0;
        int n = 0;
        for (String ch : ChatConfig.channels()) n += ChatDatabase.get().dao().unread(ChatCrypto.room(ch));
        return n;
    }
}
