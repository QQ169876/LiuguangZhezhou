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
import java.util.ArrayList;
import java.util.List;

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

    /**
     * 发送纯文字。断线时不插本地占位、不清输入框（由 UI 根据返回值决定）；
     * 发送帧投递失败时撤回已插入的本地占位，避免留下一条谁都收不到的「幽灵消息」。
     */
    public SendResult sendText(String channel, String text) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(text)) return result(false, "EMPTY", 0);
        if (!ChatClient.get().connected()) return offline("文字");
        String localId = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("text", text.trim());
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            localId = id;
            sendLocal(channel, "text", payload.toString(), null, id);
            if (!ChatClient.get().sendMessage(channel, "text", payload.toString(), null, id)) {
                rollbackLocal(id);
                return offline("文字");
            }
            return result(true, "", 0);
        } catch (Exception ignored) {
            if (localId != null) rollbackLocal(localId);
            return result(false, "EXCEPTION", 0);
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

    /**
     * 播放详情页「分享」入口（马先生 12-16）：先让用户选要分享到哪个已加入频道，
     * 选中后才发。以前是直接分享到当前频道，没得选。
     * 两端 VideoActivity 共用这一份，避免频道选择逻辑重复。
     *
     * @param activity 用于弹单选框；null / 已结束的 Activity 直接忽略
     */
    public static void showShareChannelDialog(android.app.Activity activity, String title, String pic) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!LowSpec.chat()) {
            com.fongmi.android.tv.utils.Notify.show("当前设备未启用交流模块");
            return;
        }
        // 用与 WS 订阅一致的口径：当前频道 + 已加入列表去重。
        // 只取 channels() 会漏掉「当前频道但不在已加入列表」（锁屏切频道 / 卡片回写会产生），
        // 且那时会误报「请先在交流中设置频道」，比旧逻辑还退一步。
        java.util.List<String> joined = ChatClient.joinedChannels();
        if (joined.isEmpty()) {
            com.fongmi.android.tv.utils.Notify.show("请先在交流中设置频道");
            return;
        }
        String cur = ChatConfig.channel();
        java.util.List<String> chs = joined;
        CharSequence[] items = new CharSequence[chs.size()];
        for (int i = 0; i < chs.size(); i++) {
            items[i] = chs.get(i).equals(cur) ? chs.get(i) + "（当前频道）" : chs.get(i);
        }
        // TV 遥控器关键（马先生 12-16 特别叮嘱）：用 setItems 的「方向键移焦点 → 确定键选中并立即执行」，
        // 不用 setSingleChoiceItems（它只在点击/DPAD_CENTER 时回调、方向键只移焦点不改选中态，
        // 还得再移到「分享」按钮二次确认，TV 上极易出现「选不到频道」）。
        // MaterialAlertDialogBuilder 是项目 TV 端一贯用法（见 PushChoice / ClearDialog），
        // 手机触屏与 TV 遥控器操作方式一致。
        try {
            new com.google.android.material.dialog.MaterialAlertDialogBuilder(activity)
                    .setTitle("选择分享到的频道")
                    .setItems(items, (d, which) -> {
                        String channel = chs.get(which);
                        SendResult r = get().share(channel, title, pic);
                        if (r != null && r.ok) {
                            com.fongmi.android.tv.utils.Notify.show("已分享到频道：" + channel);
                        } else {
                            // 失败别谎报成功；给用户看人话，不暴露 OFFLINE / LOW_SPEC 这类内部码
                            String code = r == null ? "" : r.code;
                            com.fongmi.android.tv.utils.Notify.show(TextUtils.isEmpty(code) || "OFFLINE".equals(code)
                                    ? "分享未发送：交流服务器未连接" : "分享未发送，请稍后重试");
                        }
                    })
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Exception ignored) {
            // 页面正在切换 / 被回收，这次就不弹了
        }
    }

    /** TV 播放页分享：海报 + 片名 */
    public SendResult share(String channel, String title, String pic) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(title)) return result(false, "EMPTY", 0);
        if (!ChatClient.get().connected()) return offline("分享");
        String localId = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("title", clean(title));
            payload.put("pic", pic == null ? "" : pic);
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            localId = id;
            sendLocal(channel, "share", payload.toString(), null, id);
            if (!ChatClient.get().sendMessage(channel, "share", payload.toString(), null, id)) {
                rollbackLocal(id);
                return offline("分享");
            }
            return result(true, "", 0);
        } catch (Exception ignored) {
            if (localId != null) rollbackLocal(localId);
            return result(false, "EXCEPTION", 0);
        }
    }

    /**
     * 设置分享码走交流通道（马先生 2026-12-02）：kind=setting，卡片里带加密分享码，
     * 对方点一下就弹风险确认 → 合并/覆盖 → 去重导入。码本身已 AES-GCM 加密，服务端只见到密文。
     * summary 是「点播源、收藏…」的内容摘要，让接收方在卡片上就能看到带了什么（约定 2026-12-02 补完）。
     */
    public SendResult sendSettingShare(String channel, String title, String code) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || TextUtils.isEmpty(code)) return result(false, "EMPTY", 0);
        if (!ChatClient.get().connected()) return offline("设置分享");
        String localId = null;
        try {
            JSONObject payload = new JSONObject();
            payload.put("title", clean(title));
            payload.put("code", code);
            com.fongmi.android.tv.share.ShareCode.Payload p = com.fongmi.android.tv.share.ShareCode.decode(code);
            payload.put("summary", p == null ? "内容无法预览（分享码可能已损坏）" : clean(p.summary()));
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            localId = id;
            sendLocal(channel, "setting", payload.toString(), null, id);
            if (!ChatClient.get().sendMessage(channel, "setting", payload.toString(), null, id)) {
                rollbackLocal(id);
                return offline("设置分享");
            }
            return result(true, "", 0);
        } catch (Exception ignored) {
            if (localId != null) rollbackLocal(localId);
            return result(false, "EXCEPTION", 0);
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

    /**
     * 生成本次发送的结果并同步刷新兼容用的 lastResult。
     * 语音与附件都在后台线程发送，上层现在直接用返回值，不再依赖全局 lastResult —— 否则
     * 两条消息并发时，失败提示会读到另一条的结果，报出错误的失败原因。
     */
    private static SendResult result(boolean ok, String code, long limit) {
        SendResult r = new SendResult();
        r.ok = ok;
        r.code = code == null ? "" : code;
        r.limit = limit;
        lastResult = r;
        return r;
    }

    /** 断线：不上传、不插本地占位，明确返回 OFFLINE，由 UI 提示「未发送」 */
    private static SendResult offline(String what) {
        com.fongmi.android.tv.utils.DebugLog.d("Chat", what + "未发送：交流服务器未连接");
        return result(false, "OFFLINE", 0);
    }

    /** 本地占位已插入、发送帧却投递失败：把这条谁都收不到的幽灵消息从库和列表里撤掉 */
    /** 12-16：服务端拒绝（如昵称命中黑名单）时，按帧里的 id 撤回已插入的本地占位气泡 */
    public static void rollbackSend(String id) {
        if (TextUtils.isEmpty(id)) return;
        rollbackLocal(id);
    }

    private static void rollbackLocal(String id) {
        try {
            ChatDatabase.get().dao().delete(id);
            ChatEvent.remove(id);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "发送投递失败，已撤回本地占位 id=" + id);
        } catch (Throwable ignored) {
        }
    }

    /** 名称清洗：去控制字符、限长 100 */
    public static String clean(String s) {
        if (s == null) return "";
        String r = s.replaceAll("[\\x00-\\x1f\\x7f]", "").trim();
        return r.length() > 100 ? r.substring(0, 100) : r;
    }

    /** 发送语音（文件选择器旧路径）：先加密后上传，再发消息 */
    public SendResult sendVoice(String channel, Uri uri) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        return sendFile(channel, uri, "voice", "m4a");
    }

    /**
     * 按住说话录完直发：从已录制的文件读取字节，加密上传后发语音消息。
     * 时长以 payload 里的整数 sec 为准；fileName 仍带「语音N秒」只为兼容旧客户端显示。
     */
    public SendResult sendVoiceFile(String channel, File file, int seconds) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || file == null || !file.exists()) return result(false, "EMPTY", 0);
        String localId = null;
        try {
            byte[] plain;
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            java.io.FileInputStream in = new java.io.FileInputStream(file);
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
            in.close();
            plain = bos.toByteArray();
            if (plain.length == 0) return result(false, "EMPTY", 0);

            int limit = ChatClient.get().limitOf("media");
            if (plain.length > limit) {
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音超限额 " + plain.length + ">" + limit);
                return result(false, "TOO_LARGE", limit);
            }

            byte[] head = new byte[Math.min(8, plain.length)];
            System.arraycopy(plain, 0, head, 0, head.length);
            int sec = Math.max(1, seconds); // 全链路只保留整数秒
            String name = "语音" + sec + "秒.m4a";
            ChatLimits.FileInfo info = ChatLimits.FileInfo.create(name, plain.length, ChatCrypto.magic(head));
            byte[] cipherBytes = ChatCrypto.encryptBytes(channel, plain);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音上传 明文=" + plain.length + "B 密文=" + cipherBytes.length + "B cat=" + info.cat + " magic=" + info.magic);
            // 上传走独立 HTTP，耗时可能几秒；上传完再判一次连接，期间断线就不该插本地气泡。
            ChatClient.UploadResult up = ChatClient.get().uploadChecked(channel, info, cipherBytes);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音上传结果 ok=" + up.ok + " code=" + up.code + " limit=" + up.limit);
            if (!up.ok) return result(false, up.code, up.limit);
            // 上传耗时半秒到一秒，期间可能撞上重连窗口。这里只在后台线程等连接恢复，
            // 不再拿一次 connected() 快照就把已上传成功的语音判成「未发送」。
            if (!ChatClient.get().awaitConnected(1500)) return offline("语音");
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
            localId = id;
            sendLocal(channel, "voice", payload.toString(), info, id);
            if (!ChatClient.get().sendMessage(channel, "voice", payload.toString(), info, id)) {
                rollbackLocal(id);
                return offline("语音");
            }
            return result(true, "", 0);
        } catch (Exception e) {
            if (localId != null) rollbackLocal(localId); // 插了占位就异常，别留幽灵消息
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "语音发送异常：" + e);
            return result(false, "EXCEPTION", 0);
        }
    }

    /**
     * 网盘登录态以附件形式发到选定频道（马先生 2026-12-18）：与聊天附件同一套加密/限额，
     * 载荷是 CookieShare.pack() 打出来的那份 JSON。
     * ⚠️ kind 必须用服务端白名单里的 file（chat-server/main.go 只认 text/share/voice/file/setting，
     * 新 kind 会被强改成 text，对方就只剩空白框）；是不是登录态靠 payload 的 cookie 标记认。
     */
    public SendResult sendCookieShare(String channel, byte[] plain) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || plain == null || plain.length == 0) return result(false, "EMPTY", 0);
        String localId = null;
        try {
            String name = com.fongmi.android.tv.share.CookieShare.FILE_NAME;
            String cat = ChatLimits.categoryOf(name);
            int limit = ChatClient.get().limitOf(cat);
            if (plain.length > limit) return result(false, "TOO_LARGE", limit);
            byte[] head = new byte[Math.min(8, plain.length)];
            System.arraycopy(plain, 0, head, 0, head.length);
            ChatLimits.FileInfo info = ChatLimits.FileInfo.create(name, plain.length, ChatCrypto.magic(head));
            byte[] cipherBytes = ChatCrypto.encryptBytes(channel, plain);
            ChatClient.UploadResult up = ChatClient.get().uploadChecked(channel, info, cipherBytes);
            if (!up.ok) return result(false, up.code, up.limit);
            if (!ChatClient.get().awaitConnected(1500)) return offline("登录态附件");
            cacheCipher(info.id, cipherBytes);
            JSONObject payload = new JSONObject();
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            payload.put("fileId", info.id);
            payload.put("fileName", info.name);
            payload.put(com.fongmi.android.tv.share.CookieShare.FLAG, 1);
            // 老客户端不认这个标记，会按普通附件显示；text 兜底保证任何解析路径都不会出现空白框
            payload.put("text", "分享了网盘登录状态（点击导入）");
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            localId = id;
            sendLocal(channel, com.fongmi.android.tv.share.CookieShare.KIND, payload.toString(), info, id);
            if (!ChatClient.get().sendMessage(channel, com.fongmi.android.tv.share.CookieShare.KIND, payload.toString(), info, id)) {
                rollbackLocal(id);
                return offline("登录态附件");
            }
            return result(true, "", 0);
        } catch (Exception e) {
            if (localId != null) rollbackLocal(localId);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "登录态附件发送异常：" + e);
            return result(false, "EXCEPTION", 0);
        }
    }

    /** 发送附件：先加密后上传，再发消息 */
    public SendResult sendFile(String channel, Uri uri, String kind, String forceExt) {
        if (!LowSpec.chat()) return result(false, "LOW_SPEC", 0);
        if (TextUtils.isEmpty(channel) || uri == null) return result(false, "EMPTY", 0);
        String localId = null;
        try {
            String name = forceExt != null ? "voice." + forceExt : fileName(uri);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            InputStream in = App.get().getContentResolver().openInputStream(uri);
            if (in == null) return result(false, "EMPTY", 0);
            int total = 0;
            String cat = ChatLimits.categoryOf(name);
            int limit = ChatClient.get().limitOf(cat);
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > limit) {
                    in.close();
                    return result(false, "TOO_LARGE", limit);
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
            if (!up.ok) return result(false, up.code, up.limit);
            if (!ChatClient.get().awaitConnected(1500)) return offline("附件");
            cacheCipher(info.id, cipherBytes);

            JSONObject payload = new JSONObject();
            payload.put("nick", ChatConfig.nick().isEmpty() ? ChatConfig.deviceId().substring(0, 6) : ChatConfig.nick());
            payload.put("dev", ChatConfig.deviceId());
            payload.put("fileId", info.id);
            payload.put("fileName", info.name);
            String id = java.util.UUID.randomUUID().toString().replace("-", "");
            localId = id;
            sendLocal(channel, kind, payload.toString(), info, id);
            if (!ChatClient.get().sendMessage(channel, kind, payload.toString(), info, id)) {
                rollbackLocal(id);
                return offline("附件");
            }
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "附件发送完成 kind=" + kind + " magic=" + info.magic);
            return result(true, "", 0);
        } catch (Exception e) {
            if (localId != null) rollbackLocal(localId);
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "附件发送异常：" + e);
            return result(false, "EXCEPTION", 0);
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

    /**
     * 手动「清除交流模块缓存」：清空本机聊天库、全部附件密文、图片/视频与语音的明文缓存、
     * 内存里的下载 / 失败标记、首页未读角标，并通知页面清屏。
     *
     * 只清本机：服务器地址、昵称、频道、各项开关、局域网 / WebDAV 同步设置一律不动，
     * 服务端与其它设备上的消息也不受影响。服务端暂存期内的消息在下次进入交流页或重连时
     * 会自然补拉回来，这里不做任何删除云端数据的动作。
     *
     * 文件 IO 较多，调用方请放后台线程。返回删掉的缓存文件数。
     */
    public int clearCache() {
        if (!LowSpec.chat()) return 0;
        int n = 0;
        ChatDatabase.get().dao().clear();
        File[] files = ChatLimits.dir().listFiles();
        if (files != null) for (File f : files) if (f.isFile() && f.delete()) n++;
        n += ChatMedia.clearAll(App.get());
        n += ChatVoicePlayer.clearDecoded(App.get());
        ChatConfig.clearUnread();
        ChatConfig.clearVoiceUnplayed(); // 记录都清了，未播标记一并清（全部按已听处理）
        ChatLockSignal.clear(null); // 锁屏页的红点 / 自动切频道信号也跟着清，别留已删记录的幽灵红点
        ChatMediaCard.get().refreshCard(); // 卡片标题别继续挂着已经删掉的最后一条消息
        // 在途历史回包会把刚清空的库又填回来：先丢请求、再短暂屏蔽过期回包
        ChatClient.get().dropPendingHistory(2000);
        ChatEvent.cleared();
        ChatEvent.unread();
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "手动清除交流缓存 文件=" + n + " 聊天库已清空");
        return n;
    }

    /**
     * 「按频道清理记录及附件」：只清指定频道在本机的记录和它引用到的附件，
     * 不退出频道、不动其它频道、不动任何设置，也不删服务端数据。
     *
     * 附件密文按 fileId 全局混放在同一个目录（不分频道），所以必须先从该房间记录里
     * 取出自己引用到的 fileId 再逐个删，不能整目录清空，否则会误删别的频道的语音 / 图片。
     * 语音明文、媒体明文、内存里的下载标记同样按这批 id 精确清理。
     *
     * 文件 IO 较多，调用方请放后台线程。返回删掉的附件文件数。
     */
    public int clearChannel(String channel) {
        return clearChannel(channel, true);
    }

    /**
     * notify=false 供「退出并删除本地记录」用：附件一起清掉，但不要发清屏事件，
     * 否则退出后返回交流页会按 pendingReload 去重新拉一个已经退出的频道。
     */
    public int clearChannel(String channel, boolean notify) {
        if (!LowSpec.chat() || TextUtils.isEmpty(channel)) return 0;
        String room = ChatCrypto.room(channel);
        List<String> ids;
        try {
            ids = ChatDatabase.get().dao().fileIds(room);
        } catch (Throwable t) {
            ids = new ArrayList<>();
        }
        if (ids == null) ids = new ArrayList<>();
        ChatVoicePlayer.get().stop(); // 正在播的可能就是该频道的语音，先停再删明文
        int n = ChatLimits.deleteFiles(ids);
        n += ChatMedia.deleteFiles(App.get(), ids);
        n += ChatVoicePlayer.deleteDecoded(App.get(), ids);
        ChatDatabase.get().dao().clear(room);
        ChatLockSignal.clear(channel); // 该频道锁屏红点一并清掉
        ChatConfig.clearVoiceUnplayed(channel); // 只清这个频道的未播标记，别的频道照旧提醒
        ChatMediaCard.get().refreshCard(); // 卡片标题同步刷新
        // 只丢该房间的在途历史回包，避免清空后又被旧回包填回；其它频道照常补拉
        ChatClient.get().dropPendingHistory(room, 2000);
        if (notify) ChatEvent.cleared(channel);
        com.fongmi.android.tv.utils.DebugLog.d("Chat", "按频道清理 " + channel
                + " 记录已清 附件文件=" + n + " 引用数=" + ids.size() + " notify=" + notify);
        return n;
    }

    public int unread() {
        if (!LowSpec.chat()) return 0;
        int n = 0;
        for (String ch : ChatConfig.channels()) n += ChatDatabase.get().dao().unread(ChatCrypto.room(ch));
        return n;
    }
}
