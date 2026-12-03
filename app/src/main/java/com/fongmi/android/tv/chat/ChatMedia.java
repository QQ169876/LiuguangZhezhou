package com.fongmi.android.tv.chat;

import android.content.Context;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.text.TextUtils;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 交流里的图片 / 视频附件：密文缓存 → 解密成可直接展示的明文文件。
 *
 * 三处共用这一份：列表缩略图（ChatAdapter）、内置查看器（ChatActivity → ChatMediaActivity）、
 * 发送端（ChatManager 上传成功后把密文写进本地缓存，自己发的图片才能立刻显示）。
 * 明文只落在应用私有 cacheDir/chat_media/ 下，带真实扩展名以便 Glide / ExoPlayer 识别；
 * 系统存储紧张时会自动回收，另有 7 天清理。
 */
public final class ChatMedia {

    private static final Set<String> IN_FLIGHT = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static final Set<String> FAILED = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    /** 后台算好的原始宽高，主线程显示时直接取，不在 UI 线程碰 MediaMetadataRetriever */
    private static final Map<String, int[]> SIZES = new ConcurrentHashMap<>();
    /** 下载 / 解密 / 写明文全局串行：TV 盒子堆上限小，多张大图同时解密会把内存顶爆 */
    private static final Object FILE_LOCK = new Object();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2, r -> {
        Thread t = new Thread(r, "chat-media");
        t.setDaemon(true);
        return t;
    });

    private ChatMedia() {
    }

    public static boolean isImage(String name) {
        String n = name == null ? "" : name.toLowerCase();
        return n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".gif") || n.endsWith(".webp");
    }

    public static boolean isVideo(String name) {
        String n = name == null ? "" : name.toLowerCase();
        return n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".mkv");
    }

    public static boolean isMedia(String name) {
        return isImage(name) || isVideo(name);
    }

    /** 明文缓存文件：保留真实后缀，Glide 与 ExoPlayer 才能按格式解码 */
    public static File plainFile(Context ctx, ChatMessage m) {
        return new File(dir(ctx), safe(m.fileId) + ext(m.fileName));
    }

    private static File dir(Context ctx) {
        File d = new File(ctx.getApplicationContext().getCacheDir(), "chat_media");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private static String safe(String id) {
        return id == null ? "media" : id.replaceAll("[^A-Za-z0-9_-]", "");
    }

    private static String ext(String name) {
        String e = "";
        if (name != null) {
            int p = name.lastIndexOf('.');
            if (p >= 0 && p < name.length() - 1) {
                e = name.substring(p).toLowerCase().replaceAll("[^a-z0-9.]", "");
            }
        }
        if (e.length() > 1 && e.length() <= 6) return e;
        // 文件名没带标准后缀时按类型补一个，避免 Glide / ExoPlayer 因为 .bin 认不出格式
        if (isImage(name)) return ".jpg";
        if (isVideo(name)) return ".mp4";
        return ".bin";
    }

    /**
     * 同步准备明文文件：本地已有密文缓存就直接解密，没有则先向服务端下载。
     * 含同步 HTTP 与文件 IO，必须在后台线程调用。失败返回 null。
     */
    public static File prepare(Context ctx, ChatMessage m) {
        if (m == null || TextUtils.isEmpty(m.fileId) || TextUtils.isEmpty(m.channel)) return null;
        File plain = plainFile(ctx, m);
        if (plain.exists() && plain.length() > 0) {
            ensureSize(m, plain);
            return plain;
        }
        // 双重检查 + 全局串行：列表按需下载与用户点开可能同时打到同一个 fileId，
        // 避免并发重复下载、并发写同一个明文文件；TV 上也保证同一时刻只解一张大图。
        synchronized (FILE_LOCK) {
            if (plain.exists() && plain.length() > 0) {
                ensureSize(m, plain);
                return plain;
            }
            try {
                File cipher = ChatLimits.file(m.fileId);
                if (!cipher.exists() || cipher.length() <= 12) {
                    if (!ChatClient.get().download(m.channel, m.fileId, cipher)) return null;
                }
                byte[] all = readAll(cipher);
                byte[] data = ChatCrypto.decryptBytes(m.channel, all);
                if (data.length == 0) {
                    // 密文损坏 / 频道密钥对不上：删掉坏缓存，下次点击可重新下载
                    cipher.delete();
                    return null;
                }
                FileOutputStream fos = new FileOutputStream(plain);
                fos.write(data);
                fos.close();
                if (!plain.exists() || plain.length() == 0) return null;
                com.fongmi.android.tv.utils.DebugLog.d("Chat", "媒体解密完成 id=" + m.fileId + " " + data.length + "B");
                ensureSize(m, plain);
                return plain;
            } catch (Exception e) {
                return null;
            }
        }
    }

    /** 后台线程里读原始宽高并缓存；主线程只取缓存，绝不做视频元数据 / 整图解码这类重活 */
    private static void ensureSize(ChatMessage m, File plain) {
        try {
            if (m.fileId == null || SIZES.containsKey(m.fileId)) return;
            SIZES.put(m.fileId, size(plain, isVideo(m.fileName)));
        } catch (Throwable ignored) {
        }
    }

    public static int[] cachedSize(String fileId) {
        return fileId == null ? null : SIZES.get(fileId);
    }

    /**
     * 后台准备，完成后回调（回调运行在后台线程，需要刷 UI 的调用方自己 post 到主线程）。
     * 同一 fileId 只跑一个任务；失败记入 FAILED，避免列表滚动时反复重试下载。
     */
    public static void prepareAsync(Context ctx, ChatMessage m, Runnable done) {
        if (m == null || TextUtils.isEmpty(m.fileId) || FAILED.contains(m.fileId)) return;
        if (!IN_FLIGHT.add(m.fileId)) return;
        final Context app = ctx.getApplicationContext();
        POOL.execute(() -> {
            try {
                File f = prepare(app, m);
                if (f != null) FAILED.remove(m.fileId);
                else FAILED.add(m.fileId);
                if (done != null) done.run();
            } catch (Throwable ignored) {
                FAILED.add(m.fileId);
            } finally {
                IN_FLIGHT.remove(m.fileId);
            }
        });
    }

    public static boolean failed(String fileId) {
        return FAILED.contains(fileId);
    }

    /** 用户主动点开时清掉失败标记，允许重新下载 */
    public static void clearFailed(String fileId) {
        if (fileId != null) FAILED.remove(fileId);
    }

    /** 清掉 7 天前的明文缓存（密文缓存由 ChatLimits.cleanExpired 负责） */
    public static int cleanExpired(Context ctx) {
        File[] files = dir(ctx).listFiles();
        if (files == null) return 0;
        long cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000;
        int n = 0;
        for (File f : files) {
            if (f.isFile() && f.lastModified() < cutoff && f.delete()) n++;
        }
        return n;
    }

    /**
     * 手动「清除交流模块缓存」：删掉全部媒体明文缓存，并重置内存里的下载 / 失败 / 尺寸标记。
     * 不重置会让刚清完缓存的列表仍以为某条附件「下载失败」或沿用旧宽高，看着像没清干净。
     * 返回删掉的明文文件数。
     */
    public static int clearAll(Context ctx) {
        IN_FLIGHT.clear();
        FAILED.clear();
        SIZES.clear();
        File[] files = dir(ctx).listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (f.isFile() && f.delete()) n++;
        }
        return n;
    }

    /**
     * 按频道清理：明文文件名是「safe(fileId) + 真实扩展名」，只删引用到的那批 fileId，
     * 同时把这些 id 从内存标记里摘掉，保证下次进入能重新下载。返回删除数。
     */
    public static int deleteFiles(Context ctx, java.util.Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        java.util.Set<String> stems = new java.util.HashSet<>();
        for (String id : ids) {
            if (id == null || id.isEmpty()) continue;
            stems.add(safe(id));
            // 内存标记用的是原始 fileId（prepareAsync / ensureSize 的 key），一并摘掉
            IN_FLIGHT.remove(id);
            FAILED.remove(id);
            SIZES.remove(id);
        }
        if (stems.isEmpty()) return 0;
        File[] files = dir(ctx).listFiles();
        if (files == null) return 0;
        int n = 0;
        for (File f : files) {
            if (!f.isFile()) continue;
            String name = f.getName();
            int dot = name.lastIndexOf('.');
            String stem = dot > 0 ? name.substring(0, dot) : name;
            if (stems.contains(stem) && f.delete()) n++;
        }
        return n;
    }

    private static byte[] readAll(File f) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[8192];
        int k;
        while ((k = in.read(buf)) != -1) bos.write(buf, 0, k);
        in.close();
        return bos.toByteArray();
    }

    /**
     * 媒体原始宽高：图片用 inJustDecodeBounds（不解码整图），视频用 MediaMetadataRetriever；
     * 读不到时给 4:3 / 16:9 的默认比例，保证缩略图尺寸仍然合理。
     */
    public static int[] size(File f, boolean video) {
        if (video) {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(f.getAbsolutePath());
                int w = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                int h = parseInt(mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                if (w > 0 && h > 0) return new int[]{w, h};
            } catch (Exception ignored) {
            } finally {
                try {
                    mmr.release();
                } catch (Exception ignored) {
                }
            }
            return new int[]{16, 9};
        }
        try {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(f.getAbsolutePath(), o);
            if (o.outWidth > 0 && o.outHeight > 0) return new int[]{o.outWidth, o.outHeight};
        } catch (Exception ignored) {
        }
        return new int[]{4, 3};
    }

    private static int parseInt(String s) {
        try {
            return s == null ? 0 : Integer.parseInt(s.trim());
        } catch (Exception e) {
            return 0;
        }
    }
}
