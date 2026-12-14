package com.fongmi.android.tv.webdav;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.sync.Owner;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.SpiderVault;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 点播源 jar 登录态（spider）的独立 WebDAV 同步（马先生 2026-12-14 定）。
 *
 * 背景：原本 spider 跟全部同步数据挤在 sync.json 里，实测占 82.3%（29.4 万 / 35.8 万字符），
 * 而且是 jar 自己随时改写的不可控内容（files/TV 下的 cookie 文件、spUtils、夸克临时 URL …）。
 * 它一写断，整份文件就解不开、要抢救丢尾部，连累记录/收藏一起丢（前几次同步混乱的根源）。
 * 拆成 spider.json 后：
 *   ① 主 sync.json 降到约 6.3 万字符，不再被这个大字段拖累；
 *   ② spider 写坏只影响它自己，记录/收藏的 JSON 仍是完好小文件；
 *   ③ 主文件不再因「看一集剧」就整份 PUT 大块登录态。
 *
 * 口径：沿用原先 mergeCredential 的「谁变过听谁的，两边都变过以本机为准」，
 * 但有自己的一份基线（不跟主文件的三方合并 / guardLocalLoss 混在一起）。
 * 登录态跟着账号走：基线文件名带 Owner.id(DAV)，换账号自动切一份。
 *
 * 升级兼容：老版 sync.json 里还带着 spider 字段时，读主文件后由
 * {@link #adoptFrom(WebDavData)} 把那一份迁到 spider.json，之后主文件不再带它。
 */
public final class SpiderSync {

    private static final String TAG = "Sync";
    private static final String BASELINE = "webdav-spider-baseline";

    private SpiderSync() {
    }

    /** 本机的登录态：local 参与合并的那一份 */
    public static Map<String, String> local() {
        return SpiderVault.collect();
    }

    /**
     * 读远端 spider.json。返回 null =「没读到」(网络失败/解析不出来)，本轮不参与合并，
     * 免得把临时读不到当成「云端把登录态删了」→ 把本机/基线那份丢掉（12-14 同步丢记录同源的坑）。
     * 文件确实不存在（404）返回空 map，那是首次同步，正常按新增处理。
     */
    private static Map<String, String> remote() {
        try {
            String text = WebDav.get(WebDavSetting.getSpiderFileUrl());
            if (text == null) return new HashMap<>(); // 404：独立文件还没建过
            return parse(text); // null = 内容不可信（写断 / 网页登录页），交给 sync() 的 null 分支
        } catch (Exception e) {
            DebugLog.d(TAG, "登录态独立文件读不到，本轮不参与合并：" + e.getMessage());
            return null;
        }
    }

    /** 独立基线（本机文件，不上云） */
    private static File baseline() {
        return new File(App.get().getFilesDir(), BASELINE.concat("-").concat(Owner.id(Owner.DAV)).concat(".json"));
    }

    private static Map<String, String> base() {
        File file = baseline();
        if (!file.exists()) return new HashMap<>();
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[(int) file.length()];
            int read = in.read(buffer);
            Map<String, String> parsed = parse(new String(buffer, 0, Math.max(read, 0), StandardCharsets.UTF_8));
            // 基线损坏 / 空：退回空基线，别让 null 传到 merge() 的 all.putAll(b) 抛 NPE 打断整轮同步
            return parsed == null ? new HashMap<>() : parsed;
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    private static void writeBase(Map<String, String> data) {
        try (FileOutputStream out = new FileOutputStream(baseline())) {
            out.write(json(data).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            DebugLog.d(TAG, "登录态基线写入失败：" + e.getMessage());
        }
    }

    /**
     * 一轮同步：三方合并 base / local / remote，落本机，写回云端（writeBack=false 时只落本机 + 更新基线）。
     * 返回合并后的那份，供 doPull 之类直接用。
     */
    public static Map<String, String> sync(boolean writeBack) {
        Map<String, String> b = base();
        Map<String, String> l = local();
        Map<String, String> r = remote();
        if (r == null) {
            // 没读到远端：只按本机落地，不写云端也不改基线，等下一轮读到再合并
            SpiderVault.apply(l);
            DebugLog.d(TAG, "登录态独立文件未读到，本轮只落本机 " + l.size() + " 项");
            return l;
        }
        Map<String, String> merged = merge(b, l, r);
        SpiderVault.apply(merged);
        // 读到远端就整份写回：合并结果为空往往正是「删除」生效，若因空而跳过 PUT，
        // 云端旧值还在，下轮会被当成「云端新增」把删掉的登录态复活。
        // 例外（向下兼容）：独立文件是空的、本机却有一份登录态时，说明还在从老版
        // sync.json 迁移的窗口里，此时绝不写空文件把云端占住 —— 否则 adoptFrom 会把
        // 这个空文件误判成「已迁移」，老版主文件里的 spider 就永远捞不回来了。
        boolean migrationWindow = r.isEmpty() && !l.isEmpty() && b.isEmpty();
        if (writeBack && !migrationWindow) {
            try {
                WebDav.put(WebDavSetting.getSpiderFileUrl(), json(merged));
            } catch (Exception e) {
                // 登录态写失败不该让整轮同步失败：主 sync.json 已经写完，记录/收藏是好的
                DebugLog.d(TAG, "登录态独立文件写回失败（不影响主同步）：" + e.getMessage());
            }
        }
        writeBase(merged);
        DebugLog.d(TAG, "登录态独立同步：本机 " + l.size() + " 项、云端 " + r.size() + " 项、合并 " + merged.size() + " 项");
        return merged;
    }

    /** 手动「上传」：整份覆盖云端 */
    public static void push() {
        Map<String, String> l = local();
        try {
            // 与手动「上传」整份覆盖口径一致：本机为空也要写空文件把云端清掉，并同步基线
            WebDav.put(WebDavSetting.getSpiderFileUrl(), json(l));
            writeBase(l);
        } catch (Exception e) {
            DebugLog.d(TAG, "登录态独立上传失败（不影响主同步）：" + e.getMessage());
        }
    }

    /** 手动「云端覆盖本机」：整份填入本机 */
    public static void pull() {
        Map<String, String> r = remote();
        if (r == null || r.isEmpty()) return; // 没读到 / 云端没有登录态，别把本机清掉
        SpiderVault.apply(r);
        writeBase(r);
    }

    /** adoptFrom 返回值：0=无需迁移或已迁移完成；1=本轮刚完成迁移；2=探测失败，本轮别动独立文件 */
    public static final int ADOPT_NONE = 0;
    public static final int ADOPT_DONE = 1;
    public static final int ADOPT_RETRY = 2;

    /**
     * 升级兼容：老版主 sync.json 里还带 spider 字段时，把那一份收编进独立文件。
     * 只在「独立文件里还没有实质登录态」时才迁，避免每次同步把云端的旧值又灌回来。
     * 返回三态：探测失败(2)时调用方必须**同时**跳过独立 sync 与云端主文件写回，
     * 否则本机那份会把 spider.json 占住，老主文件里的 spider 就永久捞不回来。
     */
    public static int adoptFrom(WebDavData main) {
        if (main == null || main.getData() == null) return ADOPT_NONE;
        Map<String, String> legacy = main.getData().getSpider();
        if (legacy.isEmpty()) return ADOPT_NONE;
        try {
            String existing = WebDav.get(WebDavSetting.getSpiderFileUrl());
            if (existing != null) {
                Map<String, String> already = parse(existing);
                // 向下兼容的关键：只有独立文件里已经有「实质登录态」才算迁移完成。
                // 空的 {}、上次 PUT 中断留下的半截、网页登录页都不算 —— 老版客户端还在往
                // sync.json 里写带 spider 的单文件，若被一个空 spider.json 挡住，
                // 那份老登录态就再也没机会捞回来。
                if (already != null && !already.isEmpty()) return ADOPT_NONE;
                DebugLog.d(TAG, "独立文件还是空的 / 内容不可信，允许重新迁移老版登录态");
            }
        } catch (Exception e) {
            return ADOPT_RETRY; // 探不明就别动，下轮再说
        }
        try {
            Map<String, String> merged = merge(new HashMap<>(), local(), legacy);
            WebDav.put(WebDavSetting.getSpiderFileUrl(), json(merged));
            writeBase(merged);
            SpiderVault.apply(merged); // 迁移过来的登录态同时落本机，避免本轮被当成「云端删了」
            DebugLog.d(TAG, "老版主文件里的登录态已迁到独立 spider.json：" + merged.size() + " 项");
            return ADOPT_DONE;
        } catch (Exception e) {
            DebugLog.d(TAG, "登录态迁移失败（下轮重迁）：" + e.getMessage());
            return ADOPT_RETRY;
        }
    }

    /** 主文件写出前调用：把 spider 字段清掉，别再跟着 sync.json 整份传 */
    public static void strip(WebDavData data) {
        if (data != null && data.getData() != null) data.getData().setSpider(new HashMap<>());
    }

    /** 谁变过听谁的，两边都变过以本机为准（原 mergeCredential 同款口径） */
    private static Map<String, String> merge(Map<String, String> b, Map<String, String> l, Map<String, String> r) {
        Map<String, String> result = new LinkedHashMap<>();
        Map<String, String> all = new LinkedHashMap<>();
        all.putAll(b);
        all.putAll(l);
        all.putAll(r);
        for (String k : all.keySet()) {
            String bv = b.get(k), lv = l.get(k), rv = r.get(k);
            if (lv == null && rv == null) continue;         // 两边都没了 → 删除生效
            boolean lc = lv != null && !Objects.equals(lv, bv);
            boolean rc = rv != null && !Objects.equals(rv, bv);
            if (lv == null) {
                if (bv == null) result.put(k, rv);          // 基线没有、云端新增 → 收下
                // 基线有、本机没了 → 本机删了，不保留
            } else if (rv == null) {
                if (bv == null) result.put(k, lv);          // 基线没有、本机新增 → 收下
                // 基线有、云端没了 → 云端删了，不保留
            } else if (lc) {
                result.put(k, lv);                          // 本机变过（含两边都变）→ 本机
            } else if (rc) {
                result.put(k, rv);                          // 只有云端变过 → 云端
            } else {
                result.put(k, lv);                          // 都没变 → 沿用
            }
        }
        return result;
    }

    private static String json(Map<String, String> data) {
        JSONObject object = new JSONObject();
        try {
            for (Map.Entry<String, String> e : data.entrySet()) object.put(e.getKey(), e.getValue());
        } catch (Exception ignored) {
        }
        return object.toString();
    }

    /** 解析独立文件；返回 null = 内容不可信（解析失败 / 空 body / 网页登录页），不参与合并 */
    private static Map<String, String> parse(String text) {
        Map<String, String> out = new HashMap<>();
        if (text == null || text.trim().isEmpty()) return null;
        try {
            // 服务器 PUT 覆盖不截断时也可能带旧尾巴：只取第一个完整 JSON 对象
            String body = text.trim();
            if (body.startsWith("\uFEFF")) body = body.substring(1).trim();
            int end = firstObjectEnd(body);
            if (end > 0) body = body.substring(0, end);
            JSONObject object = new JSONObject(body);
            Iterator<String> it = object.keys();
            while (it.hasNext()) {
                String k = it.next();
                String v = object.optString(k, "");
                if (!v.isEmpty()) out.put(k, v);
            }
            return out; // 合法但内容为空的 {} 也算「云端确实没有」，与 404 同处理
        } catch (Exception e) {
            DebugLog.d(TAG, "登录态独立文件解析失败，本轮不参与合并");
            return null;
        }
    }

    /** 第一个完整 JSON 对象的结束位置（跳过字符串里的括号和转义符） */
    private static int firstObjectEnd(String s) {
        int depth = 0;
        boolean inString = false, escape = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inString) {
                if (escape) escape = false;
                else if (c == '\\') escape = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') {
                if (--depth == 0) return i + 1;
            }
        }
        return 0;
    }
}
