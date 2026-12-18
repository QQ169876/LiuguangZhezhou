package com.fongmi.android.tv.share;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.CookieStore;
import com.fongmi.android.tv.utils.SpiderVault;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 网盘登录态走「设置分享码 → 交流附件」这条路的打包与落地（马先生 2026-12-18）。
 *
 * 为什么单独一条路：登录态是 CookieStore.snapshot()（上限 96 项）+ SpiderVault.collect()
 * （散在 files/TV、spUtils、404 prefs，单文件可 256KB）两大包，压成一串分享码塞进
 * 96KB 的交流消息会撑爆，12-17 22:20 还因此卡死过主线程。现在把两份原始数据打成一个
 * JSON 附件，走 ChatManager 的附件通道（加密/大小上限与聊天消息同一套）直传到选定频道。
 *
 * 接收端按马先生口径**直接覆盖**：先清本机的两份登录态，再整份写回，不合并、不加确认。
 * 与局域网推送 Push.cookie()（HTTP POST 直传）互不影响，那条一个字节没动。
 */
public final class CookieShare {

    /** 附件标记：接收端凭文件名/标记认出这是登录态，而不是普通文件 */
    public static final String FILE_NAME = "login-state.json";
    /**
     * 一律用服务端白名单里的 kind=file（chat-server/main.go 只认 text/share/voice/file/setting，
     * 新 kind 会被强改成 text，接收端就只剩一个空白框）。是否登录态看 payload 里的 cookie 标记，
     * 不靠 kind 区分——这样老客户端也能显示成正常附件卡片。
     */
    public static final String KIND = "file";
    /** payload 标记：新客户端据此分流到「下载 → 直接覆盖」 */
    public static final String FLAG = "cookie";

    private CookieShare() {
    }

    /** 打包：两份登录态原样进 JSON，不压缩（附件通道的加密与聊天消息同一套） */
    public static byte[] pack() {
        JSONObject root = new JSONObject();
        try {
            root.put("v", 1);
            root.put("cookies", new JSONObject(App.gson().toJson(CookieStore.snapshot())));
            root.put("spider", new JSONObject(App.gson().toJson(SpiderVault.collect())));
        } catch (Exception ignored) {
        }
        return root.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** 直接覆盖本机登录态：解包后先清再写，不合并 */
    public static void overwrite(byte[] plain) throws Exception {
        JSONObject root = new JSONObject(new String(plain, StandardCharsets.UTF_8));
        if (root.optInt("v") != 1) throw new Exception("登录态附件版本不支持");
        Map<String, String> cookies = toMap(root.optJSONObject("cookies"));
        Map<String, String> spider = toMap(root.optJSONObject("spider"));
        // 顺序：先清干净的旧状态，再整份写回；中途失败不合并、不半套
        CookieStore.clear();
        SpiderVault.overwrite(spider);
        CookieStore.merge(cookies);
    }

    private static Map<String, String> toMap(JSONObject object) {
        Map<String, String> map = new java.util.LinkedHashMap<>();
        if (object == null) return map;
        java.util.Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String value = object.optString(key, null);
            if (key != null && value != null) map.put(key, value);
        }
        return map;
    }
}
