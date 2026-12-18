package com.fongmi.android.tv.share;

import android.util.Base64;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.bean.Star;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.utils.Push;
import com.fongmi.android.tv.webdav.WebDavData;
import com.fongmi.android.tv.webdav.WebDavSetting;
import com.github.catvod.utils.Prefers;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 设置分享码（马先生 2026-12-02）。
 *
 * 一条分享码 = 前缀 + 「gzip → AES-GCM → 自定义字母表混淆的 URL-safe Base64」。
 * 外层字符串不是标准 Base64，肉眼/扫描器看不出是配置；GCM 自带完整性校验，
 * 改一个字符就解不开，坏码不会被当成配置灌进本机。
 *
 * 可分享内容参照局域网推送的勾选清单（Push.keys），但对外分享比局域网更严：
 * 2026-12-17 起「网盘登录态」整个不进分享码（只在局域网推送里用），见 keys() 说明。
 * 导入端 ShareImport 仍认 cookies/spider 两个旧字段，保证历史码能导，不动它。
 * 本机独有键（WebDavData.localOnly：同步账号、代理、调试标记、交流昵称/设备 ID…）、
 * 源地址 Prefers、ai_ 系列、chat_ 系列一律不进通用设置，各自走专项字段且都排除身份信息。
 * 点播/直播源地址只有用户主动勾了「点播/直播」才带（与局域网推送口径一致）。
 *
 * 另有两项按马先生 2026-12-02 要求绝不出本机：
 *  - WebDAV 的「同步标识」(webdav_folder)：哪几台设备互相同步的分组锚点，别人套用会把两家数据混在一起；
 *  - 影视站(MoonTV)的账号密码：账号决定「谁的数据」，分享出去两台设备会顶同一个账号。
 * 本机这两项在导入时一律保持原值，任何码/推送都不覆盖。
 */
public class ShareCode {

    public static final String PREFIX = "LGSC1.";
    /** 交流通道一条消息不宜过大；超过这个长度的码仍可复制 / 扫码 / 浏览器录入，只是不能发到交流频道 */
    public static final int MAX_LEN = 96 * 1024;
    /** 本地用码上限：只受二维码与文本选择能力约束，不再因为「勾选太多」直接拒绝生成 */
    public static final int MAX_LEN_LOCAL = 512 * 1024;
    /** 超限提示时最多逐项探测几项，避免大包重复整包编码拖慢后台线程 */
    private static final int MAX_PROBE = 6;
    private static final int VERSION = 1;
    private static final int IV_LEN = 12;
    private static final int TAG_BITS = 128;
    private static final int BASE64_FLAGS = Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP;

    private static final String STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    private static final String SCRAMBLE = "0l2w-sdqQKZYBDWN6km5GLF1y7hUoRMHbScOafXzvrxEtJp_Cje983iPgI4uATnV";
    private static final String MASK = "liuguang-share";
    private static final int[] K = {103, 89, 32, 29, 234, 165, 135, 105, 30, 43, 21, 195, 181, 137, 125, 95, 46, 231, 208, 171, 129, 115, 20, 45, 235, 201, 191, 151, 123, 85, 20, 225};
    private static final SecureRandom RANDOM = new SecureRandom();

    public static boolean isShareCode(String text) {
        return text != null && text.trim().startsWith(PREFIX);
    }

    /**
     * 可分享项：与局域网推送勾选项一致，含「网盘登录态」（马先生 2026-12-18 改）。
     * 登录态**不进分享码**：它是散落在 files/TV、spUtils、404 prefs 里的一堆文件
     * （单文件可到 256KB、本机 43 项），压成一串字符塞进一条交流消息（96KB 上限）会撑爆、
     * 还曾在主线程拖出卡顿（12-17 22:20 线上卡死）。
     * 现在勾了 COOKIE 时走**交流附件**直传（与聊天消息同一套加密/限额），见 ShareActivity.generateAndSend；
     * 其余项照旧 encodeDetailed 出码。局域网推送 Push.cookie() 口径不变。
     */
    public static List<String> keys() {
        return new ArrayList<>(Push.keys(false));
    }

    /** 勾选项里是否带了网盘登录态（要走附件那条路，不能进分享码） */
    public static boolean hasCookie(List<String> keys) {
        return keys != null && keys.contains(Push.COOKIE);
    }

    /** 出码用的清单：把登录态剔掉，剩下的照旧压成分享码 */
    public static List<String> codeKeys(List<String> keys) {
        List<String> rest = new ArrayList<>(keys);
        rest.remove(Push.COOKIE);
        return rest;
    }

    public static int label(String key) {
        return Push.label(key);
    }

    /** 生成分享码；内容过大返回以 TOO_LARGE 开头，调用方提示精简勾选项 */
    public static String encode(List<String> keys) {
        // 旧口径保留（当前无调用点，UI 走 encodeDetailed）；直接单次编码，不做逐项体积估算
        String code = encodeRaw(keys);
        if (code.isEmpty()) return "";
        return code.length() > MAX_LEN ? "TOO_LARGE" : code;
    }

    /** 一次生成的结果：码本身 + 是否超交流上限 + 各勾选单项的编码后体积（字符数），用于给准确提示 */
    public static class EncodeResult {
        public boolean ok = false;
        public String code = "";
        public boolean chatTooLarge = false;
        /** 按体积从大到小排，元素 = 勾选项 key + "\t" + 字符数 */
        public final List<String> sizes = new ArrayList<>();
    }

    /**
     * 生成分享码并附带体积信息（马先生 12-17：勾了网盘登录态就报「勾选太多」，却不知道是哪一项）。
     * 不再因为超过 96KB 就拒绝生成：码照出，只是标记 chatTooLarge，UI 层据此禁用「发到交流」、
     * 保留复制 / 扫码 / 浏览器录入。只有超过本地上限（512KB）才判真失败。
     * 单项体积用「去掉该项后整包缩了多少」估算，比逐个 JSON 序列化更贴近 gzip 后的真实开销。
     */
    public static EncodeResult encodeDetailed(List<String> keys) {
        EncodeResult result = new EncodeResult();
        try {
            String code = encodeRaw(keys);
            if (code.isEmpty()) { result.code = ""; return result; }
            if (code.length() > MAX_LEN_LOCAL) { result.code = "TOO_LARGE"; return result; }
            result.ok = true;
            result.code = code;
            result.chatTooLarge = code.length() > MAX_LEN;
            if (result.chatTooLarge) {
                // 整包本来就已经超 96KB，逐项再编一遍开销不小：最多算 MAX_PROBE 项，够给提示即可。
                // 用 LinkedHashSet 去重，勾选项重复时不重复编码。
                List<String> sorted = new ArrayList<>();
                int probe = 0;
                for (String key : new java.util.LinkedHashSet<>(keys)) {
                    if (probe++ >= MAX_PROBE) break;
                    List<String> rest = new ArrayList<>(keys);
                    rest.remove(key);
                    String without = encodeRaw(rest);
                    long cost = without.isEmpty() ? code.length() : code.length() - without.length();
                    sorted.add(key + "\t" + Math.max(0, cost));
                }
                sorted.sort((a, b) -> Long.compare(Long.parseLong(b.substring(b.indexOf('\t') + 1)),
                        Long.parseLong(a.substring(a.indexOf('\t') + 1))));
                result.sizes.addAll(sorted);
            }
            return result;
        } catch (Exception e) {
            return result;
        }
    }

    private static String encodeRaw(List<String> keys) {
        try {
            JSONObject root = build(keys);
            byte[] plain = gzip(root.toString().getBytes(StandardCharsets.UTF_8));
            byte[] iv = new byte[IV_LEN];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, iv));
            byte[] out = c.doFinal(plain);
            byte[] all = new byte[IV_LEN + out.length];
            System.arraycopy(iv, 0, all, 0, IV_LEN);
            System.arraycopy(out, 0, all, IV_LEN, out.length);
            return PREFIX + scramble(Base64.encodeToString(all, BASE64_FLAGS));
        } catch (Exception e) {
            return "";
        }
    }

    /** 解不开（坏码 / 被改过 / 版本不对）一律返回 null，绝不半导入 */
    public static Payload decode(String text) {
        try {
            if (!isShareCode(text)) return null;
            String body = unscramble(text.trim().substring(PREFIX.length()).replaceAll("\\s", ""));
            // 生成时用了 NO_PADDING，解码前把 = 补齐，老版本 Base64 解码器更稳
            while (body.length() % 4 != 0) body = body + "=";
            byte[] all = Base64.decode(body, Base64.URL_SAFE | Base64.NO_WRAP);
            if (all.length <= IV_LEN) return null;
            byte[] iv = new byte[IV_LEN];
            byte[] enc = new byte[all.length - IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            System.arraycopy(all, IV_LEN, enc, 0, enc.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(), "AES"), new GCMParameterSpec(TAG_BITS, iv));
            JSONObject root = new JSONObject(new String(gunzip(c.doFinal(enc)), StandardCharsets.UTF_8));
            if (root.optInt("v") != VERSION) return null;
            return new Payload(root);
        } catch (Exception e) {
            return null;
        }
    }

    /* ---------- 数据组装 ---------- */

    private static JSONObject build(List<String> keys) throws Exception {
        JSONObject root = new JSONObject();
        root.put("v", VERSION);
        root.put("t", System.currentTimeMillis());
        root.put("items", new JSONArray(keys));
        boolean data = keys.contains(Push.VOD) || keys.contains(Push.LIVE) || keys.contains(Push.PREF)
                || keys.contains(Push.HISTORY) || keys.contains(Push.KEEP) || keys.contains(Push.STAR);
        if (data) root.put("b", new JSONObject(App.gson().toJson(buildBackup(keys))));
        if (keys.contains(Push.AI)) {
            JSONObject ai = new JSONObject();
            ai.put("models", AiSetting.exportJson());
            ai.put("judge", AiSetting.isEnabled());
            // 内部标记（快捷码自己人）绝不出本机：内置通道不白送
            root.put("ai", ai);
        }
        if (keys.contains(Push.WEBDAV)) {
            JSONObject dav = new JSONObject();
            dav.put("url", WebDavSetting.getUrl());
            dav.put("user", WebDavSetting.getUser());
            dav.put("pass", WebDavSetting.getPass());
            // 同步标识（folder）是本机身份，不进分享码：对方保留自己那一组，避免两边数据混在一起
            dav.put("authMode", WebDavSetting.getAuthMode());
            root.put("webdav", dav);
        }
        if (keys.contains(Push.MOON)) {
            JSONObject moon = new JSONObject();
            // 只带站点网址：账号密码决定「谁的数据」，不外带，导入方本机账号原样保留
            moon.put("url", MoonSetting.getUrl());
            root.put("moon", moon);
        }
        if (keys.contains(Push.CHAT)) {
            // syncPrefersJson 里没有昵称 / 设备 ID / 未读数，天然不带身份
            root.put("chat", new JSONObject(ChatConfig.syncPrefersJson()));
        }
        return root;
    }

    private static Backup buildBackup(List<String> keys) {
        Backup backup = new Backup();
        if (keys.contains(Push.VOD) || keys.contains(Push.LIVE)) {
            List<Config> configs = new ArrayList<>();
            if (keys.contains(Push.VOD)) configs.addAll(Config.getAll(0));
            if (keys.contains(Push.LIVE)) configs.addAll(Config.getAll(1));
            backup.setConfig(configs);
        }
        if (keys.contains(Push.HISTORY)) backup.setHistory(AppDatabase.get().getHistoryDao().findAll());
        if (keys.contains(Push.KEEP)) backup.setKeep(AppDatabase.get().getKeepDao().findAll());
        if (keys.contains(Push.STAR)) backup.setStar(Star.getAllRaw()); // 含墓碑，取消关注也能带过去
        if (keys.contains(Push.PREF)) backup.setPrefers(prefers());
        return backup;
    }

    /** 系统设置：本机独有、源地址、以及各专项设置一律不塞进来，避免重复与身份外泄 */
    private static Map<String, Object> prefers() {
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<String, ?> entry : Prefers.getPrefers().getAll().entrySet()) {
            String key = entry.getKey();
            if (key == null || WebDavData.localOnly(key) || WebDavData.isSourcePref(key)) continue;
            if (key.startsWith("ai_") || key.startsWith("webdav_") || key.startsWith("moontv_") || key.startsWith("chat_")) continue;
            if (key.equals("push_host") || key.startsWith("update_")) continue;
            result.put(key, entry.getValue());
        }
        return result;
    }

    /* ---------- 混淆 / 加解密 ---------- */

    private static byte[] key() {
        byte[] out = new byte[K.length];
        byte[] mask = MASK.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < K.length; i++) out[i] = (byte) (K[i] ^ mask[i % mask.length]);
        return out;
    }

    private static String scramble(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            int at = STD.indexOf(text.charAt(i));
            sb.append(at < 0 ? text.charAt(i) : SCRAMBLE.charAt(at));
        }
        return sb.toString();
    }

    private static String unscramble(String text) {
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            int at = SCRAMBLE.indexOf(text.charAt(i));
            sb.append(at < 0 ? text.charAt(i) : STD.charAt(at));
        }
        return sb.toString();
    }

    private static byte[] gzip(byte[] data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(data);
        }
        return bos.toByteArray();
    }

    private static byte[] gunzip(byte[] data) throws Exception {
        try (GZIPInputStream gz = new GZIPInputStream(new java.io.ByteArrayInputStream(data));
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int len;
            while ((len = gz.read(buffer)) > 0) bos.write(buffer, 0, len);
            return bos.toByteArray();
        }
    }

    /* ---------- 解出来的内容 ---------- */

    public static class Payload {
        public final JSONObject root;
        public final List<String> items = new ArrayList<>();

        Payload(JSONObject root) {
            this.root = root;
            JSONArray array = root.optJSONArray("items");
            if (array != null) for (int i = 0; i < array.length(); i++) {
                String key = array.optString(i);
                if (!key.isEmpty() && !items.contains(key)) items.add(key);
            }
        }

        public boolean has(String key) {
            return items.contains(key);
        }

        public Backup backup() {
            JSONObject object = root.optJSONObject("b");
            return object == null ? null : Backup.objectFrom(object.toString());
        }

        /** 给风险确认框看的摘要：列出都带了什么 */
        public String summary() {
            List<String> names = new ArrayList<>();
            for (String key : items) {
                switch (key) {
                    case Push.VOD -> names.add("点播源");
                    case Push.LIVE -> names.add("直播源");
                    case Push.PREF -> names.add("系统设置");
                    case Push.AI -> names.add("大模型设置");
                    case Push.WEBDAV -> names.add("WebDAV 参数（不含同步标识）");
                    case Push.COOKIE -> names.add("网盘登录态");
                    case Push.HISTORY -> names.add("播放记录");
                    case Push.KEEP -> names.add("收藏");
                    case Push.STAR -> names.add("演员关注");
                    case Push.MOON -> names.add("影视站网址（不含账号密码）");
                    case Push.CHAT -> names.add("交流设置");
                    default -> {
                    }
                }
            }
            if (names.isEmpty()) return "（空）";
            StringBuilder sb = new StringBuilder();
            for (String name : names) {
                if (sb.length() > 0) sb.append("、");
                sb.append(name);
            }
            return sb.toString();
        }
    }
}
