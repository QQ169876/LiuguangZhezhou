package com.fongmi.android.tv.chat;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.utils.DebugLog;
import com.fongmi.android.tv.utils.Task;
import com.github.catvod.net.OkHttp;

import java.util.List;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import okhttp3.CacheControl;
import okhttp3.Request;
import okhttp3.Response;

/**
 * APP 载入时的交流服务器测速择优（马先生 2026-12-03）：
 * jl.169876.us.kg / jl.12356.cool / jl.169876.xyz 是同一台服务器的不同入口，
 * 但移动 / 电信 / 联通到这三个域名的响应速度差别很大，写死主域名对部分线路并不最快。
 * 所以启动时把所有服务域名**并发**各探一次 /health，谁先回来用谁（先到先得 = 实测最快），
 * 把下标落盘，随后由 ChatClient.checkSettings() 比较签名触发一次切过去。
 *
 * 设计约束：
 * ① 全程后台，绝不阻塞启动 / 主线程；任何异常静默吞掉，沿用当前入口即可。
 * ② 只测「同一批平替服务域名」，旧直连 IP 只是连接兜底，不参与择优（否则会选回 IP）。
 * ③ 用户自建服务器只有一个候选，直接不测，不把用户流量导到官方域名。
 * ④ 全都不通（刚开机没网、服务器维护）时不改下标，避免把当前可用入口弄丢。
 * ⑤ 每个进程只测一次；结果落盘，下次启动先沿用上次最快的，再重新测一遍应对线路变化。
 */
public final class ChatServerProbe {

    private static final String TAG = "ChatServer";
    /** 单次探活超时：备用域名走 CDN 冷启动握手可能要 3~9 秒（Updater 同款），给足但并发不等待慢的 */
    private static final int TIMEOUT = 8000;
    private static volatile boolean started;

    private ChatServerProbe() {
    }

    public static void boot() {
        if (started) return;
        started = true;
        if (!com.fongmi.android.tv.setting.LowSpec.chat()) return;
        Task.execute(ChatServerProbe::probe);
    }

    private static void probe() {
        List<String> list;
        try {
            list = ChatConfig.serverCandidates();
        } catch (Throwable t) {
            DebugLog.d(TAG, "候选地址读取失败 " + t);
            return;
        }
        if (list == null || list.size() <= 1) return; // 自建服务器只有一个入口，不必测

        ExecutorService pool = null;
        try {
            pool = Executors.newFixedThreadPool(list.size());
            ExecutorCompletionService<Integer> ecs = new ExecutorCompletionService<>(pool);
            int submitted = 0;
            for (int i = 0; i < list.size(); i++) {
                final String base = list.get(i);
                if (!ChatConfig.isServiceDomain(base)) continue; // 旧直连只兜底，不参与择优
                final int at = i;
                ecs.submit(() -> ping(base) ? at : null);
                submitted++;
            }
            if (submitted == 0) return;
            long deadline = System.currentTimeMillis() + TIMEOUT + 1000;
            for (int i = 0; i < submitted; i++) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                Future<Integer> f = ecs.poll(left, TimeUnit.MILLISECONDS);
                if (f == null) break;
                Integer win = f.get();
                if (win == null) continue; // 这个入口没通，继续等下一个先到的
                ChatConfig.useServer(win);
                DebugLog.d(TAG, "测速最快入口 " + list.get(win) + "（候选 " + submitted + " 个）");
                // 稍等 ChatClient 起完再检查签名；地址变了才切一次，没连上时 start() 自然用新地址
                App.post(() -> ChatClient.get().checkSettings(), 1500);
                return;
            }
            DebugLog.d(TAG, "服务域名均未响应，沿用 " + ChatConfig.httpBase());
        } catch (Throwable t) {
            DebugLog.d(TAG, "测速异常 " + t);
        } finally {
            if (pool != null) pool.shutdownNow();
        }
    }

    /** /health 是服务端匿名只读端点，回显 {"ok":true,…}，拿来当探活最轻 */
    private static boolean ping(String base) {
        try {
            Request req = new Request.Builder().url(base + "/health")
                    .header("Cache-Control", "no-cache")
                    .cacheControl(CacheControl.FORCE_NETWORK).get().build();
            try (Response res = OkHttp.client(TIMEOUT).newCall(req).execute()) {
                if (!res.isSuccessful() || res.body() == null) return false;
                String body = res.body().string();
                return body != null && body.contains("\"ok\"") && body.contains("true");
            }
        } catch (Throwable t) {
            return false;
        }
    }
}
