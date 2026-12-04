package com.fongmi.android.tv.setting;

import androidx.media3.common.DolbyVisionOutputPolicy;

import com.fongmi.android.tv.player.engine.PlayerEngine;
import com.github.catvod.utils.Prefers;

public class DecodeSetting {

    /**
     * 本机最后一次手动选的软 / 硬解（马先生 2026-12-04）：播放页点一下切换后就记住，
     * 之后每部剧、每次重开 APP 都沿用，不用一部部剧重复点；还是默认硬解，从没手动切过的设备行为不变。
     *
     * 键用 hwdec_ 前缀：WebDavData.localOnly 按前缀整段排除，WebDAV 上传 / 合并 / 云端覆盖清库 /
     * 局域网「系统设置」推送 / 设置分享码 / 备份恢复六条路都不带它 —— 每台设备的解码能力不同
     * （模拟器、老盒子常年要软解，真机要硬解），同步过去等于替别的设备乱改。
     */
    private static final String KEY_LAST_DECODE = "hwdec_last_decode";

    /** 读上次的解码方式；脏值一律回落硬解，避免拿去当数组下标时越界 */
    public static int getLastDecode() {
        int value = Prefers.getInt(KEY_LAST_DECODE, PlayerEngine.HARD);
        return value == PlayerEngine.SOFT || value == PlayerEngine.HARD ? value : PlayerEngine.HARD;
    }

    public static void putLastDecode(int decode) {
        if (decode != PlayerEngine.SOFT && decode != PlayerEngine.HARD) return;
        Prefers.put(KEY_LAST_DECODE, decode);
    }

    public static boolean isAudioPassThrough() {
        // 弱机（32 位老盒子）音频直通容易和硬解视频时钟对不上、造成音画不同步，
        // 默认改成关（走 PCM）。只在用户从没设过时才用这个默认值，手动设过的照旧尊重（马先生 2026-11-19）。
        boolean fallback = Prefers.getBoolean("audio_pass_through", !com.fongmi.android.tv.utils.DecodeGuard.isWeakDevice());
        return Prefers.getBoolean("decode_audio_pass_through", fallback);
    }

    public static void putAudioPassThrough(boolean audioPassThrough) {
        Prefers.put("decode_audio_pass_through", audioPassThrough);
    }

    public static boolean isAudioPrefer() {
        return Prefers.getBoolean("decode_audio_prefer", Prefers.getBoolean("audio_prefer"));
    }

    public static void putAudioPrefer(boolean audioPrefer) {
        Prefers.put("decode_audio_prefer", audioPrefer);
    }

    public static boolean isVideoPrefer() {
        return Prefers.getBoolean("decode_video_prefer", Prefers.getBoolean("video_prefer"));
    }

    public static void putVideoPrefer(boolean videoPrefer) {
        Prefers.put("decode_video_prefer", videoPrefer);
    }

    public static @DolbyVisionOutputPolicy.Mode int getDolbyVisionOutputPolicy() {
        int mode = Prefers.getInt("decode_dolby_vision_output_policy", DolbyVisionOutputPolicy.AUTO);
        return mode >= DolbyVisionOutputPolicy.AUTO && mode <= DolbyVisionOutputPolicy.ASSUME_UNSUPPORTED ? mode : DolbyVisionOutputPolicy.AUTO;
    }

    public static void putDolbyVisionOutputPolicy(@DolbyVisionOutputPolicy.Mode int mode) {
        Prefers.put("decode_dolby_vision_output_policy", mode);
    }

    public static boolean isPreferAAC() {
        return Prefers.getBoolean("decode_prefer_aac", Prefers.getBoolean("prefer_aac"));
    }

    public static void putPreferAAC(boolean preferAAC) {
        Prefers.put("decode_prefer_aac", preferAAC);
    }

    public static boolean isTunnel() {
        return Prefers.getBoolean("decode_tunnel", Prefers.getBoolean("tunnel"));
    }

    public static void putTunnel(boolean tunnel) {
        Prefers.put("decode_tunnel", tunnel);
        if (PlayerSetting.isExo() && tunnel) PlayerSetting.putRender(PlayerSetting.RENDER_SURFACE);
    }

    public static boolean isTunnelingEnabled() {
        // 画面旋转要走 TextureView，隧道模式只认 SurfaceView，转着画面的时候别开隧道
        return isTunnel() && PlayerSetting.getRender() == PlayerSetting.RENDER_SURFACE && PlayerSetting.getVideoRotate() == 0;
    }
}
