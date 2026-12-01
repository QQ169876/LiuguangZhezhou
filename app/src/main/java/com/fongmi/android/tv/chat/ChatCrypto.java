package com.fongmi.android.tv.chat;

import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.regex.Pattern;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * 频道校验、房间号派生、端到端加解密。
 * 房间号 = MD5(pepper + 频道名)，服务端只见哈希；
 * 密钥 = PBKDF2(频道名 + pepper, 15000, 256bit)，AES-GCM 加密消息体。
 * 注意：全部使用 API 23 可用的写法，不用 List.of/StandardCharsets 之外的新 API。
 */
public class ChatCrypto {

    private static final Pattern CHANNEL = Pattern.compile("^[0-9a-z\\u4e00-\\u9fa5]{6,}$");
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final int ITER = 15000;
    private static final int GCM_TAG_BITS = 128;
    private static final int IV_LEN = 12;

    public static boolean validChannel(String name) {
        return name != null && CHANNEL.matcher(name).matches();
    }

    public static String room(String channel) {
        return md5(ChatConfig.pepper() + "|" + channel);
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
            PBEKeySpec spec = new PBEKeySpec((channel + "|" + ChatConfig.pepper()).toCharArray(),
                    ChatConfig.pepper().getBytes(StandardCharsets.UTF_8), ITER, 256);
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return f.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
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
