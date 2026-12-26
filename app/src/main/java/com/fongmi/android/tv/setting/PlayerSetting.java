package com.fongmi.android.tv.setting;

import com.github.catvod.utils.Prefers;

public class PlayerSetting {

    public static final int ENGINE_EXO = 0;
    public static final int ENGINE_MPV = 1;
    public static final int RENDER_SURFACE = 0;
    public static final int RENDER_TEXTURE = 1;
    public static final int MIN_SCALE = 0;
    public static final int MAX_SCALE = 4;
    private static final int MIN_SIZE = 0;
    private static final int MAX_SIZE = 3;
    private static final int MIN_BUFFER = 1;
    private static final int MAX_BUFFER = 10;
    private static final int AUTO_BASE = 2; // 自动模式的基础倍率，卡顿后再往上临时加
    private static final String KEY_BUFFER_AUTO = "buffer_auto";
    private static final int MIN_BACKGROUND = 0;
    private static final int MAX_BACKGROUND = 2;

    public static int getEngine() {
        // 这台设备被看门狗判过一次「播着播着就没了」（多半是 MPV 内核 native 崩），本机强制回 Exo。
        // mpv_blocked 是设备本地标记，不参与同步，别的设备不会被连累。
        if (Prefers.getBoolean("mpv_blocked")) return ENGINE_EXO;
        return Math.clamp(Prefers.getInt("player_engine", ENGINE_EXO), ENGINE_EXO, ENGINE_MPV);
    }

    public static void putEngine(int engine) {
        int value = Math.clamp(engine, ENGINE_EXO, ENGINE_MPV);
        if (value == ENGINE_MPV) Prefers.put("mpv_blocked", false); // 用户手动选回 MPV = 解除封锁
        Prefers.put("player_engine", value);
        if (isExo() && DecodeSetting.isTunnel()) putRender(RENDER_SURFACE);
    }

    public static boolean isExo() {
        return getEngine() == ENGINE_EXO;
    }

    public static boolean isMpv() {
        return getEngine() == ENGINE_MPV;
    }

    public static boolean isDebug() {
        return Prefers.getBoolean("player_debug");
    }

    public static void putDebug(boolean debug) {
        Prefers.put("player_debug", debug);
    }

    public static boolean isMpvGpuNext() {
        return Prefers.getBoolean("mpv_gpu_next");
    }

    public static void putMpvGpuNext(boolean gpuNext) {
        Prefers.put("mpv_gpu_next", gpuNext);
    }

    public static boolean isMpvVulkan() {
        return Prefers.getBoolean("mpv_vulkan");
    }

    public static void putMpvVulkan(boolean vulkan) {
        Prefers.put("mpv_vulkan", vulkan);
    }

    /**
     * 画面旋转：只转画面本身，不动屏幕方向（电视、盒子锁死横屏，屏幕转不动，画面照样能转）。
     * 取值只有 0 / 90 / 180 / 270，按一次加 90°，转到一圈自动回正。
     */
    public static int getVideoRotate() {
        int value = Prefers.getInt("video_rotate", 0);
        return value % 90 == 0 ? ((value % 360) + 360) % 360 : 0;
    }

    public static void putVideoRotate(int rotate) {
        Prefers.put("video_rotate", ((rotate % 360) + 360) % 360);
    }

    public static int getRender() {
        return Math.clamp(Prefers.getInt("render", RENDER_SURFACE), RENDER_SURFACE, RENDER_TEXTURE);
    }

    /**
     * 播放真正要用的渲染方式：**画面一旋转就必须走 TextureView**。
     * <p>
     * SurfaceView 的画面是单独一层合成的，它跟得上 View 的缩放，但跟不上旋转 ——
     * 表现就是按了旋转只看到画面被缩小，方向纹丝不动（小米盒子等电视、盒子上都这样）。
     * TextureView 画在 View 层级里，旋转、缩放都跟得上，所以旋转期间临时换成它，回正再换回来。
     */
    public static int getEffectiveRender() {
        return getVideoRotate() != 0 ? RENDER_TEXTURE : getRender();
    }

    public static void putRender(int render) {
        Prefers.put("render", Math.clamp(render, RENDER_SURFACE, RENDER_TEXTURE));
        if (isExo() && DecodeSetting.isTunnel() && getRender() == RENDER_TEXTURE) DecodeSetting.putTunnel(false);
    }

    public static int getSize() {
        return Math.clamp(Prefers.getInt("size", 2), MIN_SIZE, MAX_SIZE);
    }

    public static void putSize(int size) {
        Prefers.put("size", Math.clamp(size, MIN_SIZE, MAX_SIZE));
    }

    public static int getScale() {
        return Math.clamp(Prefers.getInt("scale"), MIN_SCALE, MAX_SCALE);
    }

    public static void putScale(int scale) {
        Prefers.put("scale", Math.clamp(scale, MIN_SCALE, MAX_SCALE));
    }

    public static int getBackground() {
        // TV/legacy 端默认关后台播放（马先生 2026-12-26）：开关本来就在播放设置里，只是缺省值曾是「画中画」档，
        // 在 leanback 上等同于「开」。手机端三档（关/开/画中画）保持原缺省不动。
        // 用 contains 判断：只有从没设过这项的机器才吃新缺省；老用户存过的值一律不动，不悄悄改人配置。
        if (Prefers.getPrefers().contains("background")) return Math.clamp(Prefers.getInt("background", 2), MIN_BACKGROUND, MAX_BACKGROUND);
        int def = "leanback".equals(com.fongmi.android.tv.BuildConfig.FLAVOR_mode) ? 0 : 2;
        return Math.clamp(Prefers.getInt("background", def), MIN_BACKGROUND, MAX_BACKGROUND);
    }

    public static void putBackground(int background) {
        Prefers.put("background", Math.clamp(background, MIN_BACKGROUND, MAX_BACKGROUND));
    }

    public static boolean isBackgroundOff() {
        return getBackground() == 0;
    }

    public static boolean isBackgroundOn() {
        return getBackground() == 1 || getBackground() == 2;
    }

    public static boolean isBackgroundPiP() {
        return getBackground() == 2;
    }

    /** 缓冲档位：0 = 自动，1~10 = 手动倍率。老用户没设过仍是原来的 1 倍，不会被悄悄改成自动 */
    public static int getBufferRaw() {
        return isBufferAuto() ? 0 : getBuffer();
    }

    public static int getBuffer() {
        return Math.clamp(Prefers.getInt("buffer"), MIN_BUFFER, MAX_BUFFER);
    }

    public static boolean isBufferAuto() {
        return Prefers.getBoolean(KEY_BUFFER_AUTO);
    }

    /** 实际生效倍率：手动档原样用；自动档 = 基础 + 本视频卡顿攒出来的临时增益，绝不写回设置 */
    public static int effectiveBuffer() {
        int base = isBufferAuto() ? AUTO_BASE : getBuffer();
        return Math.clamp(base + BufferBoost.bonus(), 1, MAX_BUFFER);
    }

    /** 0 = 选自动：只记开关，原来手动设的倍率留着，切回手动还是原来那一档 */
    public static void putBuffer(int buffer) {
        if (buffer == 0) {
            Prefers.put(KEY_BUFFER_AUTO, true);
        } else {
            Prefers.put(KEY_BUFFER_AUTO, false);
            Prefers.put("buffer", Math.clamp(buffer, MIN_BUFFER, MAX_BUFFER));
        }
    }
}
