package com.fongmi.android.tv.share;

import android.app.Activity;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.bean.Backup;
import com.fongmi.android.tv.bean.Star;
import com.fongmi.android.tv.chat.ChatClient;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.db.AppDatabase;
import com.fongmi.android.tv.moontv.MoonSetting;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.utils.CookieStore;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.Push;
import com.fongmi.android.tv.utils.SpiderVault;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.webdav.SyncManager;
import com.fongmi.android.tv.webdav.WebDavSetting;
import com.github.catvod.utils.Prefers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 设置分享码的导入端：确认风险 → 选合并/覆盖 → 去重落地。
 *
 * 去重是逐类做的：
 * 播放记录/收藏/站点配置走 SyncManager.applyPush（按 cid+key / url+type 比对，内容相同直接跳过），
 * 演员关注走 Star.merge（按名字），系统设置逐键覆盖（键天然唯一），
 * 登录态是 Map（同 key 覆盖），大模型按 id+utime 合并（AiSetting.merge），
 * 交流设置逐键落地且不带昵称/设备 ID。
 *
 * 覆盖只清「播放记录 / 收藏 / 演员关注」三张表，绝不整库清空、绝不删本机正在用的点播/直播源；
 * 点播/直播源任何模式都按地址去重合并，避免一次导入把本机源弄没。
 */
public class ShareImport {

    public static void request(Activity activity, String code) {
        ShareCode.Payload payload = ShareCode.decode(code);
        if (payload == null) {
            Notify.show("分享码无效或已损坏，未导入任何内容");
            return;
        }
        Activity host = activity != null && !activity.isFinishing() ? activity : App.activity();
        if (host == null || host.isFinishing()) {
            Notify.show("请在 APP 页面打开后再导入设置");
            return;
        }
        try {
            new MaterialAlertDialogBuilder(host)
                    .setTitle("导入设置 · 风险确认")
                    .setMessage("这份分享码来自其他设备，包含：" + payload.summary()
                            + "\n\n导入会改写本机同名的设置与账号参数，播放记录、收藏会与本机数据合并或覆盖。"
                            + "含 WebDAV / MoonTV 参数时会先暂停同步，确认参数无误后再手动开启。"
                            + "只导入你信任的来源，导入后可在设置里逐项改回来。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("继续", (d, w) -> chooseMode(host, payload))
                    .show();
        } catch (Exception ignored) {
            Notify.show("当前页面无法弹出确认框，请回到设置页重试");
        }
    }

    /** 带记录/收藏/大模型时才问合并还是覆盖；只有参数类设置就直接落地 */
    private static void chooseMode(Activity activity, ShareCode.Payload payload) {
        boolean needChoice = payload.has(Push.HISTORY) || payload.has(Push.KEEP) || payload.has(Push.STAR) || payload.has(Push.AI);
        if (!needChoice) {
            apply(activity, payload, false);
            return;
        }
        try {
            new MaterialAlertDialogBuilder(activity)
                    .setTitle("导入方式")
                    .setMessage("合并：按名称/地址去重后补齐，保留本机原有数据。\n"
                            + "覆盖：先清空本机播放记录、收藏、演员关注，再导入；大模型参数也整份替换。\n"
                            + "点播/直播源两种模式都按地址去重合并，不会删除本机正在用的源。")
                    .setNegativeButton("取消", null)
                    .setNeutralButton("合并导入", (d, w) -> apply(activity, payload, false))
                    .setPositiveButton("覆盖导入", (d, w) -> apply(activity, payload, true))
                    .show();
        } catch (Exception ignored) {
            apply(activity, payload, false);
        }
    }

    private static void apply(Activity activity, ShareCode.Payload payload, boolean overwrite) {
        Task.execute(() -> {
            try {
                write(payload, overwrite);
                App.post(() -> {
                    Notify.show(overwrite ? "设置已覆盖导入（已去重）" : "设置已合并导入（已去重）");
                    try {
                        // applyPush 内部已经按 configChanged 做过配置重载和页面刷新，这里只让交流连接对齐新设置
                        ChatClient.get().checkSettings();
                    } catch (Throwable ignored) {
                    }
                });
            } catch (Throwable e) {
                App.post(() -> Notify.show("导入失败：" + (e.getMessage() == null ? "数据格式异常" : e.getMessage())));
            }
        });
    }

    private static void write(ShareCode.Payload payload, boolean overwrite) throws Exception {
        Backup backup = payload.backup();
        if (backup != null) {
            if (overwrite) {
                if (payload.has(Push.HISTORY)) AppDatabase.get().getHistoryDao().delete();
                if (payload.has(Push.KEEP)) AppDatabase.get().getKeepDao().delete();
                if (payload.has(Push.STAR)) Star.deleteAll();
            }
            SyncManager.applyPush(backup); // 内含按 key 去重、内容相同跳过
        }
        JSONObject ai = payload.root.optJSONObject("ai");
        if (ai != null) {
            String models = ai.optString("models", "");
            if (!models.trim().isEmpty()) {
                // 覆盖也先按 id 过一遍，防止分享码里本身带重复条目；合并走 AiSetting 的 id+utime 规则
                if (overwrite) Prefers.put(AiSetting.KEY_MODELS, AiSetting.merge(new JSONArray(models)).toString());
                else AiSetting.applyRemote(models);
            }
            if (ai.has("judge")) AiSetting.putEnabled(ai.optBoolean("judge"));
        }
        JSONObject dav = payload.root.optJSONObject("webdav");
        if (dav != null) {
            WebDavSetting.putUrl(dav.optString("url"));
            WebDavSetting.putUser(dav.optString("user"));
            WebDavSetting.putPass(dav.optString("pass"));
            WebDavSetting.putFolder(dav.optString("folder", WebDavSetting.getFolder()));
            WebDavSetting.putAuthMode(dav.optInt("authMode", WebDavSetting.AUTH_KEY));
            // 只落盘不启用同步：跟局域网推送一致，确认参数无误后再由用户手动开
            WebDavSetting.putEnabled(false);
        }
        JSONObject moon = payload.root.optJSONObject("moon");
        if (moon != null) {
            MoonSetting.putUrl(moon.optString("url"));
            MoonSetting.putUser(moon.optString("user"));
            MoonSetting.putPass(moon.optString("pass"));
            MoonSetting.putEnabled(false);
        }
        JSONObject cookies = payload.root.optJSONObject("cookies");
        // 导入是用户明确动作，用 merge 不看「同步 Cookie」开关；空 Map 天然不清本机
        if (cookies != null) CookieStore.merge(toMap(cookies));
        JSONObject spider = payload.root.optJSONObject("spider");
        if (spider != null) SpiderVault.apply(toMap(spider));
        JSONObject chat = payload.root.optJSONObject("chat");
        if (chat != null) ChatConfig.applySyncPrefers(chat.toString()); // 内部已挡昵称/设备 ID/未读
    }

    private static Map<String, String> toMap(JSONObject object) {
        Map<String, String> map = new HashMap<>();
        Iterator<String> keys = object.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            String value = object.optString(key, null);
            if (key != null && value != null) map.put(key, value);
        }
        return map;
    }
}
