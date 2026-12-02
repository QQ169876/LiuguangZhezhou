package com.fongmi.android.tv.webdav;

import android.util.Base64;

import org.json.JSONObject;

public class WebDavCode {

    private static final String TAG_TYPE = "type";
    private static final String TYPE = "webdav";

    public static String encode() {
        try {
            JSONObject object = new JSONObject();
            object.put(TAG_TYPE, TYPE);
            object.put("url", WebDavSetting.getUrl());
            object.put("user", WebDavSetting.getUser());
            object.put("pass", Base64.encodeToString(WebDavSetting.getPass().getBytes(), Base64.NO_WRAP));
            // 「同步标识」(folder) 是本机分组身份，不进分享码：扫码方保留自己那一组
            object.put("authMode", WebDavSetting.getAuthMode());
            return object.toString();
        } catch (Exception e) {
            return "";
        }
    }

    public static boolean isWebDav(String text) {
        if (text == null || text.isEmpty()) return false;
        if (!text.trim().startsWith("{")) return false;
        return text.contains("\"url\"") && (text.contains("\"webdav\"") || text.contains("\"user\""));
    }

    public static boolean decode(String text) {
        try {
            JSONObject object = new JSONObject(text.trim());
            if (object.has(TAG_TYPE) && !TYPE.equals(object.optString(TAG_TYPE))) return false;
            WebDavSetting.putUrl(object.optString("url"));
            WebDavSetting.putUser(object.optString("user"));
            WebDavSetting.putPass(decodePass(object.optString("pass")));
            // 老二维码可能带 folder（同步标识），一律忽略：本机自己那组不动，也不被别人的分组顶掉
            // 老二维码没有这个字段，按「密钥登录」处理，跟升级前的表现一致
            WebDavSetting.putAuthMode(object.optInt("authMode", WebDavSetting.AUTH_KEY));
            // 同步标识被本机清空时不启用同步：等用户填好标识再手动开（马先生 2026-12-02）
            WebDavSetting.putEnabled(WebDavSetting.hasFolder());
            return !WebDavSetting.getUrl().isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    private static String decodePass(String value) {
        if (value == null || value.isEmpty()) return "";
        try {
            return new String(Base64.decode(value, Base64.NO_WRAP));
        } catch (Exception e) {
            return value;
        }
    }
}
