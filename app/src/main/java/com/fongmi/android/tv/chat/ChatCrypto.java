package com.fongmi.android.tv.chat;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 频道校验、房间号派生、端到端加解密。
 * 房间号 = MD5(pepper + 频道名)，服务端只见哈希；
 * 密钥 = PBKDF2(频道名 + pepper, 15000, 256bit)，AES-GCM 加密消息体。
 * 注意：全部使用 API 23 可用的写法，不用 List.of/StandardCharsets 之外的新 API。
 *
 * 频道名规则分两层（马先生 2026-12-03 长度规划）：
 *  ① 新建 / 输入时走 validNewChannel()，严格按长度规划：
 *     数字 / 小写字母 6~16 个字符；中文 3~10 个汉字；混合按折算宽度判定，
 *     见 channelRuleError()。
 *  ② 已存在的频道名（本机已加入列表、WebDAV / 局域网同步恢复、服务端回传、
 *     启动恢复最后频道）走 validChannel()，只校验字符集与防御性上限，
 *     不再卡长度 —— 老版本没有长度上限，存量频道名里可能有超长或中英混合的，
 *     若按新规则一刀切，升级后会直接丢频道、收不到消息。
 *  房间号与密钥都由频道名派生，字符集必须始终与老版本一致（数字 / 小写字母 / 汉字），
 *  否则同一频道名会算出不同 room，历史消息全部对不上，所以这里只动长度、不动字符集。
 */
public class ChatCrypto {

    /** 存量频道名：只认合法字符集 + 非空 + 防御性上限，长度不设业务上下限（见类注释 ②） */
    private static final Pattern CHANNEL_LOOSE = Pattern.compile("^[0-9a-z\\u4e00-\\u9fa5]{1,128}$");
    /** 字符集单独一份：长度判定前先排除空格 / 大写 / 标点 / emoji 等，与老版本完全一致 */
    private static final Pattern CHANNEL_CHAR = Pattern.compile("^[0-9a-z\\u4e00-\\u9fa5]+$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITER = 15000;
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_LEN = 12;

    /** 宽松校验：给已有频道名 / 同步 / 恢复用，绝不因新长度规则把老频道判死 */
    public static boolean validChannel(String name) {
        return name != null && CHANNEL_LOOSE.matcher(name).matches();
    }

    /** 输入框统一提示文案：三处「添加 / 切换频道」共用，避免各写一份越改越不一致 */
    public static String channelHint() {
        return "数字/小写字母 6~16 位，或中文 3~10 字";
    }

    /**
     * 新建频道名校验：通过返回 null，不通过返回可直接 Toast 的具体原因。
     * 规则（马先生 2026-12-03）：
     *   纯数字 / 小写字母：6~16 个字符；
     *   纯中文汉字：3~10 个汉字；
     *   混合：1 个汉字按 2 个半角字符折算，折算总宽 6~20（正好覆盖上面两套边界），
     *         且汉字不超过 10 个、字母数字不超过 16 个。
     * 折算口径让「abc闲聊」「闲聊2026」这类常见混合名也能用，同时不会突破两套上限。
     */
    public static String channelRuleError(String name) {
        if (name == null || name.isEmpty()) return "频道名不能为空";
        if (!CHANNEL_CHAR.matcher(name).matches()) return "仅支持数字、小写字母和中文汉字";
        int han = 0, ascii = 0;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c >= '\u4e00' && c <= '\u9fa5') han++;
            else ascii++;
        }
        if (han == 0) {
            if (ascii < 6) return "数字/英文频道名至少 6 个字符（当前 " + ascii + "）";
            if (ascii > 16) return "数字/英文频道名最多 16 个字符（当前 " + ascii + "）";
            return null;
        }
        if (ascii == 0) {
            if (han < 3) return "中文频道名至少 3 个汉字（当前 " + han + "）";
            if (han > 10) return "中文频道名最多 10 个汉字（当前 " + han + "）";
            return null;
        }
        int weight = han * 2 + ascii;
        if (han > 10) return "中文最多 10 个汉字（当前 " + han + "）";
        if (ascii > 16) return "数字/英文最多 16 个字符（当前 " + ascii + "）";
        if (weight < 6) return "频道名太短（" + han + " 汉字 + " + ascii + " 字符）";
        if (weight > 20) return "频道名太长（" + han + " 汉字 + " + ascii + " 字符）";
        return null;
    }

    public static boolean validNewChannel(String name) {
        return channelRuleError(name) == null;
    }

    /**
     * 12-17 可逆房间号开关：服务端 config 帧带 roomV2=true 时置 true。
     * 老服务端（只认 32 位 md5 哈希）不带该标志 → 保持旧算法，客户端无需升级也能连。
     */
    private static volatile boolean useRoomV2 = false;

    public static void setRoomV2(boolean on) {
        useRoomV2 = on;
    }

    public static boolean isRoomV2() {
        return useRoomV2;
    }

    /** 房间号入口：双写过渡期按服务端能力切换，16 处调用点都不用改 */
    public static String room(String channel) {
        return useRoomV2 ? roomV2(channel) : md5(ChatConfig.pepper() + "|" + channel);
    }

    /** 旧版 md5 房间号（双写期比对服务端回的旧哈希用，不受 useRoomV2 开关影响） */
    public static String roomV1(String channel) {
        return md5(ChatConfig.pepper() + "|" + channel);
    }

    /** 可逆 room：r_ + base64url(频道名 UTF8 XOR 确定性 keystream)，与服务端 roomcodec.go 同款 */
    public static String roomV2(String channel) {
        if (channel == null) return "";
        byte[] plain = channel.trim().getBytes(StandardCharsets.UTF_8);
        if (plain.length == 0) return "";
        byte[] ks = roomKeystream(plain.length);
        byte[] cipher = new byte[plain.length];
        for (int i = 0; i < plain.length; i++) cipher[i] = (byte) (plain[i] ^ ks[i]);
        return "r_" + Base64.encodeToString(cipher, Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
    }

    /** 可逆 room 解出频道名；不是 r_ 前缀 / 解出的不是合法频道名返回 "" */
    public static String channelFromRoomV2(String room) {
        if (room == null || !room.startsWith("r_")) return "";
        byte[] cipher;
        try {
            cipher = Base64.decode(room.substring(2), Base64.URL_SAFE | Base64.NO_PADDING | Base64.NO_WRAP);
        } catch (Throwable ignored) {
            return "";
        }
        if (cipher.length == 0) return "";
        byte[] ks = roomKeystream(cipher.length);
        byte[] plain = new byte[cipher.length];
        for (int i = 0; i < cipher.length; i++) plain[i] = (byte) (cipher[i] ^ ks[i]);
        String ch = new String(plain, StandardCharsets.UTF_8);
        return validChannel(ch) ? ch : "";
    }

    /** 确定性 keystream：HMAC-SHA256(key, counter=1,2,...)，key = PBKDF2(pepper, "liuguang-room") */
    private static byte[] roomKeystream(int n) {
        byte[] key;
        try {
            key = pbkdf2HmacSha256(ChatConfig.pepper().getBytes(StandardCharsets.UTF_8),
                    "liuguang-room".getBytes(StandardCharsets.UTF_8), 5000, 32);
        } catch (Throwable ignored) {
            return new byte[n];
        }
        int blocks = (n + 31) / 32;
        byte[] out = new byte[blocks * 32];
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            for (int c = 1; c <= blocks; c++) {
                byte[] buf = new byte[4];
                buf[0] = (byte) (c >>> 24); buf[1] = (byte) (c >>> 16);
                buf[2] = (byte) (c >>> 8);  buf[3] = (byte) c;
                System.arraycopy(mac.doFinal(buf), 0, out, (c - 1) * 32, 32);
            }
        } catch (Throwable ignored) {
            return new byte[n];
        }
        byte[] res = new byte[n];
        System.arraycopy(out, 0, res, 0, n);
        return res;
    }

    private static String md5(String s) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] d = md.digest(s.getBytes(StandardCharsets.UTF_8));
            char[] hex = new char[32];
            final char[] digits = "0123456789abcdef".toCharArray();
            for (int i = 0; i < d.length; i++) {
                hex[i * 2] = digits[(d[i] >> 4) & 0xf];
                hex[i * 2 + 1] = digits[d[i] & 0xf];
            }
            return new String(hex);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] key(String channel) {
        try {
            // ⚠️ SecretKeyFactory("PBKDF2WithHmacSHA256") 是 Android **API 26+** 才有
            // （官方文档 SecretKeyFactory 算法表），API 23 老投影（MStar VMAI M200 / Android 6.0）
            // 会抛 NoSuchAlgorithmException → key() → RuntimeException → decrypt() 静默 catch 返回 ""，
            // 表现就是「消息收到了但没有内容、语音消息也是错的」（马先生 12-16 反馈）。
            //
            // 马先生 12-16 定：**只针对老设备**独立用 Java 自定义实现，新设备保持系统原生实现不变。
            // 这样主线包行为逐字节不变，只需重发兼容版（legacy）即可修好老投影。
            // 自定义实现派生结果与原 SecretKeyFactory 逐字节一致（JDK21 四组用例 MATCH），
            // 密钥不变 → 历史消息、新旧客户端互通全部不受影响。
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                PBEKeySpec spec = new PBEKeySpec((channel + "|" + ChatConfig.pepper()).toCharArray(),
                        ChatConfig.pepper().getBytes(StandardCharsets.UTF_8), ITER, 256);
                return javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                        .generateSecret(spec).getEncoded();
            }
            return pbkdf2HmacSha256(new String(channel + "|" + ChatConfig.pepper()).getBytes(StandardCharsets.UTF_8),
                    ChatConfig.pepper().getBytes(StandardCharsets.UTF_8), ITER, 256 / 8);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 标准 PBKDF2-HMAC-SHA256（RFC 2898）：dkLen 字节，c 次迭代，salt 为原始字节 */
    private static byte[] pbkdf2HmacSha256(byte[] password, byte[] salt, int c, int dkLen) throws Exception {
        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        int hLen = mac.getMacLength(); // SHA-256 = 32
        int l = (dkLen + hLen - 1) / hLen;
        byte[] dk = new byte[dkLen];
        byte[] u = new byte[hLen];
        byte[] t = new byte[hLen];
        int off = 0;
        for (int i = 1; i <= l; i++) {
            mac.init(new javax.crypto.spec.SecretKeySpec(password, "HmacSHA256"));
            mac.update(salt);
            mac.update((byte) (i >>> 24));
            mac.update((byte) (i >>> 16));
            mac.update((byte) (i >>> 8));
            mac.update((byte) i);
            mac.doFinal(u, 0);
            System.arraycopy(u, 0, t, 0, hLen);
            for (int j = 1; j < c; j++) {
                // doFinal 会把 Mac 重置到 init 后的状态，这里无需重复 init / 重建 SecretKeySpec，
                // 老设备（API23）上省下约 15000 次 ipad/opad 计算
                mac.update(u);
                mac.doFinal(u, 0);
                for (int k = 0; k < hLen; k++) t[k] ^= u[k];
            }
            int n = Math.min(hLen, dkLen - off);
            System.arraycopy(t, 0, dk, off, n);
            off += n;
        }
        return dk;
    }

    public static String encrypt(String channel, String plain) {
        try {
            byte[] iv = new byte[IV_LEN];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(channel), "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] out = c.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] all = new byte[iv.length + out.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(out, 0, all, iv.length, out.length);
            return Base64.encodeToString(all, Base64.NO_WRAP);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    public static String decrypt(String channel, String cipherText) {
        try {
            byte[] all = Base64.decode(cipherText, Base64.NO_WRAP);
            if (all.length <= IV_LEN) return "";
            byte[] iv = new byte[IV_LEN];
            byte[] enc = new byte[all.length - IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            System.arraycopy(all, IV_LEN, enc, 0, enc.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(channel), "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return new String(c.doFinal(enc), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    /** 二进制加密，格式与 encrypt 相同（IV + 密文），供附件使用 */
    public static byte[] encryptBytes(String channel, byte[] plain) {
        try {
            byte[] iv = new byte[IV_LEN];
            RANDOM.nextBytes(iv);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key(channel), "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            byte[] out = c.doFinal(plain);
            byte[] all = new byte[iv.length + out.length];
            System.arraycopy(iv, 0, all, 0, iv.length);
            System.arraycopy(out, 0, all, iv.length, out.length);
            return all;
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    /** 二进制解密，供附件下载后使用 */
    public static byte[] decryptBytes(String channel, byte[] all) {
        try {
            if (all == null || all.length <= IV_LEN) return new byte[0];
            byte[] iv = new byte[IV_LEN];
            byte[] enc = new byte[all.length - IV_LEN];
            System.arraycopy(all, 0, iv, 0, IV_LEN);
            System.arraycopy(all, IV_LEN, enc, 0, enc.length);
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key(channel), "AES"), new GCMParameterSpec(GCM_TAG_BITS, iv));
            return c.doFinal(enc);
        } catch (Exception e) {
            return new byte[0];
        }
    }

    /** 附件明文头，用于服务端分类校验（内容仍加密） */
    public static String magic(byte[] head) {
        if (head == null) return "";
        int n = Math.min(8, head.length);
        byte[] b = new byte[n];
        System.arraycopy(head, 0, b, 0, n);
        // ISO BMFF（mp4/m4a/mov/3gp）：前 4 字节是 box size，"ftyp" 落在偏移 4，不在开头。
        // 老服务端按「开头前缀」匹配魔数，会把自家录的 .m4a 语音误判为 MAGIC_MISMATCH；
        // 这里把声明窗口对齐到 ftyp 起点（仍是文件真实字节），新旧服务端都能通过。
        if (n >= 8 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            byte[] aligned = new byte[n - 4];
            System.arraycopy(b, 4, aligned, 0, n - 4);
            b = aligned;
        }
        StringBuilder sb = new StringBuilder();
        final char[] digits = "0123456789abcdef".toCharArray();
        for (byte x : b) {
            sb.append(digits[(x >> 4) & 0xf]).append(digits[x & 0xf]);
        }
        return sb.toString();
    }
}
