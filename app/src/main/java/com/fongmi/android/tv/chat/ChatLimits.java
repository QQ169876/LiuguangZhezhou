package com.fongmi.android.tv.chat;

import java.io.File;
import java.util.UUID;

/** 附件分类与本地缓存目录管理。 */
public class ChatLimits {

    public static final String[] CATS = {"media", "doc", "apk", "zip", "other"};

    public static class FileInfo {
        public String id;
        public String name;
        public String cat;
        public long size;
        public String magic;

        public static FileInfo create(String name, long size, String magic) {
            FileInfo f = new FileInfo();
            f.id = UUID.randomUUID().toString().replace("-", "");
            f.name = name;
            f.cat = categoryOf(name);
            f.size = size;
            f.magic = magic;
            return f;
        }
    }

    /** 与服务端 categoryOf 保持一致 */
    public static String categoryOf(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".apk")) return "apk";
        if (n.endsWith(".zip") || n.endsWith(".rar") || n.endsWith(".7z") || n.endsWith(".tar") || n.endsWith(".tgz") || n.endsWith(".gz")) return "zip";
        if (n.endsWith(".pdf") || n.endsWith(".doc") || n.endsWith(".docx") || n.endsWith(".xls") || n.endsWith(".xlsx") || n.endsWith(".ppt") || n.endsWith(".pptx") || n.endsWith(".txt") || n.endsWith(".md")) return "doc";
        if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".mp3") || n.endsWith(".m4a") || n.endsWith(".aac") || n.endsWith(".ogg") || n.endsWith(".mp4") || n.endsWith(".webm") || n.endsWith(".amr")) return "media";
        return "other";
    }

    public static String label(String cat) {
        if ("media".equals(cat)) return "媒体";
        if ("doc".equals(cat)) return "文档";
        if ("apk".equals(cat)) return "安装包";
        if ("zip".equals(cat)) return "压缩包";
        return "其他";
    }

    /** 本地附件目录 */
    public static File dir() {
        File dir = new File(com.github.catvod.utils.Path.cache(), "chat");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    public static File file(String id) {
        return new File(dir(), id + ".bin");
    }

    /** 按频道清理：只删这个频道记录引用到的附件密文，不动其它频道的缓存。返回删除数 */
    public static int deleteFiles(java.util.Collection<String> ids) {
        if (ids == null || ids.isEmpty()) return 0;
        int n = 0;
        for (String id : ids) {
            if (id == null || id.isEmpty()) continue;
            File f = file(id);
            if (f.isFile() && f.delete()) n++;
        }
        return n;
    }

    /**
     * 清理超过 7 天的本地附件 —— 语音与其它附件一视同仁，不再特殊保留。
     * 客户端本地缓存统一 7 天过期：TV 盒子 / 电视存储空间有限，到期自动删除省空间；
     * 7 天内向前听历史语音靠本地缓存，与服务端无关。
     * 服务端另有独立的 24 小时离线语音 TTL，作用在服务端缓存上，两者对象不同、互不干扰。
     * 用户手动「清缓存」时 ChatManager.clearCache() 清库 + 清全部附件，是唯一的立即清空入口。
     */
    public static int cleanExpired() {
        int n = 0;
        long cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000;
        File[] files = dir().listFiles();
        if (files == null) return 0;
        for (File f : files) {
            if (!f.isFile() || f.lastModified() >= cutoff) continue;
            if (f.delete()) n++;
        }
        return n;
    }
}
