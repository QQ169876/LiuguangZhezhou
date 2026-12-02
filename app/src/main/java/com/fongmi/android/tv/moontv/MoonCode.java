package com.fongmi.android.tv.moontv;

import org.json.JSONObject;

/**
 * 影视站参数分享码：只分享站点网址，账号密码一律不出本机。
 * 账号决定「谁的数据」，两台设备顶同一个账号会把观看记录、收藏混在一起；
 * 导入方保留自己已填的账号，确认无误后再手动启用同步。
 */
public class MoonCode {

    private static final String TAG_TYPE = "type";
    private static final String TYPE = "moontv";

    public static String encode() {
        try {
            JSONObject object = new JSONObject();
            object.put(TAG_TYPE, TYPE);
            object.put("url", MoonSetting.getUrl());
            return object.toString();
        } catch (Exception e) {
            return "";
        }
    }

    /** 扫码页识别：新码只有 type=moontv + url，不再有 user 字段，得单独认 */
    public static boolean isMoon(String text) {
        if (text == null || !text.trim().startsWith("{")) return false;
        return text.contains("\"moontv\"") && text.contains("\"url\"");
    }

    /**
     * 扫码导入只写站点网址，不启用同步。
     * 老二维码可能带 user/pass，一律忽略：本机账号原样保留，不顶别人的号。
     * 由用户确认账号无误后手动打开「启用同步」。
     */
    public static boolean decode(String text) {
        if (text == null || !text.trim().startsWith("{")) return false;
        try {
            JSONObject object = new JSONObject(text.trim());
            if (object.has(TAG_TYPE) && !TYPE.equals(object.optString(TAG_TYPE))) return false;
            String url = object.optString("url");
            if (url.isEmpty()) return false;
            MoonSetting.putUrl(url);
            MoonSetting.putEnabled(false);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
