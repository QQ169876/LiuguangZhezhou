package com.fongmi.android.tv.share;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import com.fongmi.android.tv.App;
import com.fongmi.android.tv.R;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.chat.ChatManager;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.utils.Notify;
import com.fongmi.android.tv.utils.QrHelper;
import com.fongmi.android.tv.utils.Task;
import com.fongmi.android.tv.utils.Util;
import com.github.catvod.utils.Prefers;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * 设置分享码主页面：APP 主设置 →「分享」。手机 / TV 两端共用一套纯代码 UI。
 *
 * 「分享本机设置」按局域网同步那套勾选项挑内容，然后**直接列出已加入的交流频道，选一个就发**
 * （马先生 2026-12-17：生成码再复制是多此一举，照视频详情页的分享模式来）。
 * 分享码只在后台生成、加密后直接投进交流通道，不再上屏、不进剪贴板——超长文本塞进
 * TextView / ClipData 会把主线程卡死（22:20 那次线上卡死即此因）。
 * 「导入设置」支持扫码、浏览器录入、手动粘贴三种入口，统一走 ShareImport 的风险确认 → 合并/覆盖 → 去重落地。
 */
public class ShareActivity extends AppCompatActivity {

    public static void start(Activity activity) {
        if (!LowSpec.sync()) { LowSpec.block(activity); return; }
        activity.startActivity(new Intent(activity, ShareActivity.class));
    }

    private LinearLayout root;
    private ImageView qrImage;
    private TextView qrTip;

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null) return;
        String text = result.getData().getStringExtra("address");
        if (text != null && !text.isEmpty()) ShareImport.request(this, text.trim());
    });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUI());
    }

    @Override
    protected void onResume() {
        super.onResume();
        consumePending(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        consumePending(intent);
    }

    /** 浏览器辅助录入页提交后回到本页（或 APP 被拉到前台）时，把待导入码交给风险确认流程 */
    private void consumePending(Intent intent) {
        String code = intent == null ? "" : intent.getStringExtra("share_code");
        if (TextUtils.isEmpty(code)) code = Prefers.getString("share_pending_code");
        if (TextUtils.isEmpty(code)) return;
        Prefers.put("share_pending_code", "");
        if (intent != null) intent.removeExtra("share_code");
        ShareImport.request(this, code);
    }

    private View buildUI() {
        boolean tv = Util.isLeanback();
        int pad = dp(tv ? 24 : 16);

        ScrollView scroll = new ScrollView(this);
        scroll.setLayoutParams(new ViewGroup.LayoutParams(-1, -1));
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(0xFF121212);

        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ScrollView.LayoutParams(-1, -2));
        ViewCompat.setOnApplyWindowInsetsListener(scroll, (v, insets) -> {
            int top = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top;
            int bottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom;
            root.setPadding(pad, pad + top, pad, pad + bottom);
            return insets;
        });

        addTitle("设置分享码", tv);
        addTip("参照局域网同步的勾选项挑内容，然后选一个已加入的交流频道直接发过去，对方在频道里点开卡片即可导入。昵称、设备 ID、同步账号等本机身份不会出现在分享内容里；WebDAV 参数不含「同步标识」，影视站参数不含账号密码，这两项导入后仍保留本机自己的。", tv);

        addButton("分享本机设置", v -> chooseItems());
        addButton("导入设置", v -> chooseImport());
        addButton("浏览器辅助录入（显示二维码）", v -> showLanQr());

        qrTip = new TextView(this);
        qrTip.setText("提示：下面的二维码只用于「浏览器辅助录入」，手机扫码后在网页里粘贴分享码即可导入本机。");
        qrTip.setTextColor(0xFFAAAAAA);
        qrTip.setTextSize(tv ? 15 : 13);
        LinearLayout.LayoutParams tipLp = new LinearLayout.LayoutParams(-2, -2);
        tipLp.topMargin = dp(18);
        root.addView(qrTip, tipLp);

        qrImage = new ImageView(this);
        qrImage.setAdjustViewBounds(true);
        qrImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
        qrImage.setVisibility(View.GONE);
        int size = dp(tv ? 260 : 220);
        LinearLayout.LayoutParams imgLp = new LinearLayout.LayoutParams(size, size);
        imgLp.gravity = Gravity.CENTER_HORIZONTAL;
        imgLp.topMargin = dp(12);
        root.addView(qrImage, imgLp);
        return scroll;
    }

    /* ---------- 分享 ---------- */

    private void chooseItems() {
        List<String> keys = ShareCode.keys();
        String[] items = new String[keys.size() + 1];
        boolean[] checked = new boolean[keys.size() + 1];
        items[0] = "全选 / 全不选";
        for (int i = 0; i < keys.size(); i++) items[i + 1] = getString(ShareCode.label(keys.get(i)));
        AlertDialog dialog = new MaterialAlertDialogBuilder(this)
                .setTitle("选择要分享的内容")
                .setMultiChoiceItems(items, checked, (d, which, isChecked) -> {
                    checked[which] = isChecked;
                    if (which != 0) return;
                    AlertDialog alert = (AlertDialog) d;
                    for (int i = 1; i < items.length; i++) {
                        checked[i] = isChecked;
                        alert.getListView().setItemChecked(i, isChecked);
                    }
                })
                .setNegativeButton("取消", null)
                .setPositiveButton("下一步", (d, w) -> {
                    List<String> picked = new ArrayList<>();
                    for (int i = 1; i < items.length; i++) if (checked[i]) picked.add(keys.get(i - 1));
                    if (picked.isEmpty()) {
                        Notify.show("请至少勾选一项");
                        return;
                    }
                    chooseChatChannel(picked);
                }).create();
        dialog.show();
    }

    /**
     * 勾完内容直接列已加入频道，选一个就发（马先生 2026-12-17，照视频详情页分享模式）。
     * 口径照 ChatManager.showShareChannelDialog：当前频道 + 已加入列表去重，
     * 用 setItems 让 TV 遥控器方向键移焦点、确定键即选中即发送。
     * 分享码在后台线程生成后直接投交流通道，绝不上屏、不进剪贴板。
     */
    private void chooseChatChannel(List<String> keys) {
        if (!com.fongmi.android.tv.setting.LowSpec.chat()) {
            Notify.show("当前设备未启用交流模块");
            return;
        }
        List<String> chs = com.fongmi.android.tv.chat.ChatClient.joinedChannels();
        if (chs.isEmpty()) {
            Notify.show("请先在交流中设置频道");
            return;
        }
        String cur = ChatConfig.channel();
        CharSequence[] items = new CharSequence[chs.size()];
        for (int i = 0; i < chs.size(); i++) {
            items[i] = chs.get(i).equals(cur) ? chs.get(i) + "（当前频道）" : chs.get(i);
        }
        try {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("选择分享到的频道")
                    .setItems(items, (d, which) -> generateAndSend(keys, chs.get(which)))
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Exception ignored) {
        }
    }

    /**
     * 后台生成 → 直接发送；不在主线程碰大字符串、不塞 TextView / ClipData。
     * 勾了「网盘登录态」时这项不进分享码，改走交流附件（马先生 2026-12-18），
     * 其余项照旧出码；两份都发到用户选定的同一个频道。
     */
    private void generateAndSend(List<String> keys, String channel) {
        Task.execute(() -> {
            boolean cookie = ShareCode.hasCookie(keys);
            List<String> codeKeys = ShareCode.codeKeys(keys);
            ShareCode.EncodeResult r = codeKeys.isEmpty() ? null : ShareCode.encodeDetailed(codeKeys);
            byte[] cookieData = cookie ? CookieShare.pack() : null;
            App.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (r != null) {
                    if (!r.ok || r.code.isEmpty()) {
                        Notify.show("TOO_LARGE".equals(r.code) ? "内容过多，请分开少勾几项再分享" : "生成分享内容失败，请重试");
                        return;
                    }
                    if (r.chatTooLarge) {
                        Notify.show(overLimitTip(r));
                        return;
                    }
                }
                // 发送本身也要在后台：sendSettingShare 内部会 decode 整包算摘要、还要再加密一遍组帧，
                // 附件上传也要加密，放主线程同样会卡死。只把「结果回话」切回主线程。
                sendInBackground(channel, r == null ? "" : r.code, cookieData);
            });
        });
    }

    private void sendInBackground(String channel, String code, byte[] cookieData) {
        Task.execute(() -> {
            final ChatManager.SendResult result = code.isEmpty() ? null : ChatManager.get().sendSettingShare(channel, "设置分享码", code);
            final ChatManager.SendResult cookie = cookieData == null ? null : ChatManager.get().sendCookieShare(channel, cookieData);
            final boolean codeOk = result == null || result.ok;
            final boolean cookieOk = cookie == null || cookie.ok;
            final String err = !codeOk ? result.code : (cookie == null ? "" : cookie.code);
            App.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (codeOk && cookieOk) {
                    Toast.makeText(this, "已发到频道：" + channel, Toast.LENGTH_SHORT).show();
                } else if (result != null && cookie != null && codeOk != cookieOk) {
                    // 两份只成功了一份：如实说，别把已发出去的那份也说成没发
                    Toast.makeText(this, cookieOk ? "登录状态已发到频道：" + channel + "，设置码发送失败"
                            : "设置码已发到频道：" + channel + "，登录状态发送失败", Toast.LENGTH_LONG).show();
                } else {
                    Toast.makeText(this, "OFFLINE".equals(err) ? "交流服务器未连接，未发送，请检查网络后重试"
                            : "发送失败，请检查交流服务器连接后重试", Toast.LENGTH_LONG).show();
                }
            });
        });
    }

    /** 超长时给具体是哪几项占空间，不再笼统一句「勾选太多」 */
    private String overLimitTip(ShareCode.EncodeResult r) {
        StringBuilder sb = new StringBuilder("内容超过交流通道上限（约 96KB），未发送。占空间最多的几项：");
        int n = 0;
        for (String s : r.sizes) {
            if (n >= 3) break;
            int at = s.indexOf('\t');
            if (at < 0) continue;
            String key = s.substring(0, at);
            long cost;
            try {
                cost = Long.parseLong(s.substring(at + 1));
            } catch (NumberFormatException e) {
                continue;
            }
            if (cost <= 0) continue;
            sb.append("\n· ").append(getString(ShareCode.label(key))).append(" 约 ").append(cost / 1024).append(" KB");
            n++;
        }
        if (n == 0) sb.append("\n（无法细算，可试着分开分享）");
        sb.append("\n想发到交流，就分两次、每次少勾几项。");
        return sb.toString();
    }

    /* ---------- 导入 ---------- */

    private void chooseImport() {
        String[] menu = {"扫码导入（手机端）", "浏览器辅助录入", "手动粘贴分享码"};
        new MaterialAlertDialogBuilder(this)
                .setTitle("导入设置")
                .setItems(menu, (d, which) -> {
                    if (which == 0) scan();
                    else if (which == 1) showLanQr();
                    else paste();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    /** ScanActivity 只在 mobile sourceSet 里，main 代码用反射调，TV 端自然降级 */
    private void scan() {
        try {
            Class<?> cls = Class.forName("com.fongmi.android.tv.ui.activity.ScanActivity");
            launcher.launch(new Intent(this, cls));
        } catch (Throwable e) {
            Notify.show("当前设备没有扫码页面，请用浏览器辅助录入或手动粘贴");
        }
    }

    private void paste() {
        EditText edit = new EditText(this);
        edit.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        edit.setHint("粘贴 LGSC1. 开头的分享码");
        edit.setTextColor(Color.WHITE);
        edit.setHintTextColor(0xFF888888);
        int pad = dp(16);
        LinearLayout box = new LinearLayout(this);
        box.setPadding(pad, pad, pad, pad);
        box.addView(edit, new LinearLayout.LayoutParams(-1, -2));
        new MaterialAlertDialogBuilder(this)
                .setTitle("导入设置")
                .setView(box)
                .setNegativeButton("取消", null)
                .setPositiveButton("导入", (d, w) -> {
                    String text = edit.getText().toString().trim();
                    if (text.isEmpty()) return;
                    ShareImport.request(this, text);
                })
                .show();
    }

    private void showLanQr() {
        Server.get().start();
        Bitmap bitmap = QrHelper.encode(Server.get().getAddress(11), 640);
        if (bitmap == null) {
            Notify.show("内置服务未就绪，请稍后重试");
            return;
        }
        qrImage.setVisibility(View.VISIBLE);
        qrImage.setImageBitmap(bitmap);
        qrTip.setText("手机扫上面二维码打开浏览器辅助录入页，粘贴分享码后提交即可导入本机。");
        Notify.show("请用手机扫码，在网页里粘贴分享码");
    }

    /* ---------- 纯代码 UI 小工具 ---------- */

    private void addTitle(String text, boolean tv) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(Color.WHITE);
        view.setTextSize(tv ? 24 : 20);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.bottomMargin = dp(6);
        root.addView(view, lp);
    }

    private void addTip(String text, boolean tv) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextColor(0xFFAAAAAA);
        view.setTextSize(tv ? 15 : 13);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.bottomMargin = dp(18);
        root.addView(view, lp);
    }

    private void addButton(String text, View.OnClickListener click) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setFocusable(true);
        button.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.bottomMargin = dp(10);
        root.addView(button, lp);
    }

    private int dp(int value) {
        return Math.round(getResources().getDisplayMetrics().density * value);
    }
}
