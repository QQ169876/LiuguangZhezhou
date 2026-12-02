package com.fongmi.android.tv.chat;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.FileInputStream;

/**
 * 微信式短语音录制：按住说话，松手结束。
 * MediaRecorder 用 MPEG-4 容器 + AAC 编码输出 .m4a，文件头含 ftyp，
 * 能过服务端 media 分类的 magic 校验（服务端无需改动）。
 * 只用 API 23 可用的写法，最长 60 秒，超时自动结束并回调。
 *
 * 【时长口径 2026-12-02】旧版用 System.currentTimeMillis() 墙钟差值：TV 盒子联网校时 /
 * 系统时间跳变时差值会离谱（马先生反馈「发的语音时长不准」），且浮层按 floor、最终按 round，
 * 同一段录音会一个显示 3 秒一个显示 4 秒。现改为：单调时钟 SystemClock.elapsedRealtime +
 * 优先读 m4a 容器头里的真实时长（与实际播放一致，纯字节解析、不调系统媒体服务，
 * 老盒子也稳），两者统一四舍五入、只保留整数秒。
 */
public class ChatRecorder {

    public interface Listener {
        /** 到达最大时长，调用方应在主线程结束并发送 */
        void onMaxDuration();
    }

    private static final int MAX_MS = 60000;
    private final Handler main = new Handler(Looper.getMainLooper());
    private MediaRecorder recorder;
    private File output;
    private long startAt;
    private boolean recording;
    private Listener listener;

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isRecording() {
        return recording;
    }

    public File getOutput() {
        return output;
    }

    /** 当前音量幅值（0..32767），供录音浮层的音量条实时显示；未录音或异常返回 0 */
    public int amplitude() {
        if (!recording || recorder == null) return 0;
        try {
            return recorder.getMaxAmplitude();
        } catch (Exception e) {
            return 0;
        }
    }

    /** 已录秒数，供录音浮层计时显示；与最终发送值同一口径（整数、四舍五入） */
    public int elapsedSec() {
        if (!recording) return 0;
        return roundSec(SystemClock.elapsedRealtime() - startAt);
    }

    /** 最大录音秒数，用于最后 10 秒倒计时提示 */
    public static int maxSec() {
        return MAX_MS / 1000;
    }

    /** 开始录音，返回是否成功启动 */
    public boolean start(Context context) {
        if (recording) return false;
        try {
            File dir = ChatLimits.dir();
            output = new File(dir, "voice_" + System.currentTimeMillis() + ".m4a");
            recorder = new MediaRecorder();
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(64000);
            recorder.setAudioSamplingRate(44100);
            recorder.setOutputFile(output.getAbsolutePath());
            recorder.setMaxDuration(MAX_MS);
            recorder.setOnInfoListener((mr, what, extra) -> {
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) {
                    main.post(() -> {
                        if (recording && listener != null) listener.onMaxDuration();
                    });
                }
            });
            recorder.prepare();
            recorder.start();
            startAt = SystemClock.elapsedRealtime(); // 单调时钟，不受系统校时 / 休眠影响
            recording = true;
            return true;
        } catch (Exception e) {
            release();
            return false;
        }
    }

    /**
     * 结束录音，返回时长秒数（整数，0 表示时间太短或失败）。
     * 调用方拿到 0 时应丢弃文件；拿到正数时用 getOutput() 发送。
     * 优先用录音文件自身的时长（MediaMetadataRetriever 读 m4a），因为 MediaRecorder 启动 /
     * flush 有延迟，墙钟差值常比实际音频长或短；读不到时（部分老盒子）才回退单调时钟差值。
     */
    public int stop() {
        if (!recording) return 0;
        long ms = SystemClock.elapsedRealtime() - startAt;
        boolean stopFailed = false;
        try {
            recorder.stop();
        } catch (Exception e) {
            // 录满 60 秒时 MediaRecorder 会自行停止并回调 onMaxDuration，此时再 stop() 常抛异常。
            // 旧版把 ms 直接归零，导致这段明明录了 60 秒的语音被判成「太短」丢掉。
            stopFailed = true;
        }
        release();
        recording = false;
        // 文件所有权已交给调用方（ChatActivity 在后台线程里上传、发完自己删明文）。
        // 这里把 output 置空，之后 onDestroy 里的 cancel() 就不会把正在上传的录音文件删掉 ——
        // 旧版用户「松手后立刻退出交流页」偶发语音发送失败，根因就在这里。
        File done = output;
        output = null;
        if (done == null || !done.exists() || done.length() == 0) return 0;
        // 容器里的 mvhd 时长最可信，且不受 stop() 是否抛异常影响：只要 moov 已写全，
        // 就说明音频已正常收尾，可以照常发送。
        long fileMs = durationOf(done);
        // stop() 失败且容器没写全时才丢弃，避免把播不了的坏文件发出去。
        if (fileMs <= 0 && stopFailed) {
            com.fongmi.android.tv.utils.DebugLog.d("Chat", "录音容器未写全且 stop 失败，放弃本次录音");
            return 0;
        }
        int seconds = roundSec(fileMs > 0 ? fileMs : ms);
        com.fongmi.android.tv.utils.DebugLog.d("Chat",
                "录音时长 单调=" + ms + "ms 文件=" + fileMs + "ms 最终=" + seconds + "秒 stopFailed=" + stopFailed);
        if (seconds < 1) return 0;
        return Math.min(seconds, 60);
    }

    /** 统一口径：毫秒四舍五入成整数秒，只保留整数，浮层与最终时长完全一致 */
    private static int roundSec(long ms) {
        return ms <= 0 ? 0 : (int) ((ms + 500) / 1000);
    }

    /**
     * 读 m4a 容器 moov/mvhd 里的真实时长（毫秒）；解析失败返回 -1，由调用方回退单调时钟。
     * 不用 MediaMetadataRetriever：那要连系统媒体服务，老盒子/TV 上可能卡住松手这一下；
     * 这里只读文件字节，语音最长 60 秒 @64kbps 约 480KB，主线程几毫秒就完事。
     */
    private static long durationOf(File f) {
        try {
            long len = f.length();
            if (len <= 0 || len > 2L * 1024 * 1024) return -1;
            byte[] d = new byte[(int) len];
            FileInputStream in = new FileInputStream(f);
            int off = 0, n;
            while (off < d.length && (n = in.read(d, off, d.length - off)) != -1) off += n;
            in.close();
            if (off != d.length) return -1;
            int i = -1;
            for (int k = 0; k + 24 <= d.length; k++) {
                if (d[k] == 'm' && d[k + 1] == 'v' && d[k + 2] == 'h' && d[k + 3] == 'd') {
                    i = k;
                    break;
                }
            }
            if (i < 0) return -1;
            int p = i + 4; // box header 之后是 mvhd payload
            int version = d[p] & 0xFF;
            long ts, dur;
            if (version == 0) {
                if (p + 20 > d.length) return -1;
                ts = u32(d, p + 12);
                dur = u32(d, p + 16);
            } else {
                if (p + 32 > d.length) return -1;
                ts = u32(d, p + 20);
                dur = u64(d, p + 24);
            }
            if (ts <= 0 || dur <= 0) return -1;
            return dur * 1000 / ts;
        } catch (Exception e) {
            return -1;
        }
    }

    private static long u32(byte[] d, int p) {
        return ((long) (d[p] & 0xFF) << 24) | ((long) (d[p + 1] & 0xFF) << 16)
                | ((long) (d[p + 2] & 0xFF) << 8) | (d[p + 3] & 0xFF);
    }

    private static long u64(byte[] d, int p) {
        return (u32(d, p) << 32) | u32(d, p + 4);
    }

    /** 取消录音并删除文件 */
    public void cancel() {
        if (recording) {
            try {
                recorder.stop();
            } catch (Exception ignored) {
            }
        }
        release();
        recording = false;
        if (output != null && output.exists()) output.delete();
        output = null;
    }

    private void release() {
        if (recorder != null) {
            try {
                recorder.release();
            } catch (Exception ignored) {
            }
            recorder = null;
        }
    }
}
