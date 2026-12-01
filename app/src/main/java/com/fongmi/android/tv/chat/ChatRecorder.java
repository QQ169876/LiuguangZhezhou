package com.fongmi.android.tv.chat;

import android.content.Context;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;

import java.io.File;

/**
 * 微信式短语音录制：按住说话，松手结束。
 * MediaRecorder 用 MPEG-4 容器 + AAC 编码输出 .m4a，文件头含 ftyp，
 * 能过服务端 media 分类的 magic 校验（服务端无需改动）。
 * 只用 API 23 可用的写法，最长 60 秒，超时自动结束并回调。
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

    /** 已录秒数，供录音浮层计时显示 */
    public int elapsedSec() {
        if (!recording) return 0;
        return (int) ((System.currentTimeMillis() - startAt) / 1000);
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
            startAt = System.currentTimeMillis();
            recording = true;
            return true;
        } catch (Exception e) {
            release();
            return false;
        }
    }

    /**
     * 结束录音，返回时长秒数（0 表示时间太短或失败）。
     * 调用方拿到 0 时应丢弃文件；拿到正数时用 getOutput() 发送。
     */
    public int stop() {
        if (!recording) return 0;
        long ms = System.currentTimeMillis() - startAt;
        try {
            recorder.stop();
        } catch (Exception e) {
            ms = 0;
        }
        release();
        recording = false;
        if (output == null || !output.exists() || output.length() == 0) return 0;
        int seconds = (int) ((ms + 500) / 1000);
        if (seconds < 1) return 0;
        return Math.min(seconds, 60);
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
