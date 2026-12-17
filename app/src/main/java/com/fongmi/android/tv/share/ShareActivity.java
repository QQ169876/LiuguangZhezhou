package com.fongmi.android.tv.share;

import com.fongmi.android.tv.setting.LowSpec;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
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
 * 「分享本机设置」按局域网同步那套勾选项挑内容，生成混淆加密码，可复制、扫码、发到交流频道，
 * 也可以让对方用浏览器辅助录入页粘贴；「导入设置」支持扫码、浏览器录入、手动粘贴三种入口，
 * 统一走 ShareImport 的风险确认 → 合并/覆盖 → 去重落地。
 */
public class ShareActivity extends AppCompatActivity {

    public static void start(Activity activity) {
        if (!LowSpec.sync()) { LowSpec.block(activity); return; }
        activity.startActivity(new Intent(activity, ShareActivity.class));
    }

    private LinearLayout root;
    private ImageView qrImage;
    private TextView qrTip;
    private String lastCode = "";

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
        addTip("参照局域网同步的勾选项挑内容，生成一串加密分享码。对方扫码、粘贴到浏览器辅助录入页，或在交流频道里点开卡片即可导入；发到交流时会先让你选发到哪个已加入频道。码太长超过交流通道上限时仍可复制或用浏览器录入页，只是不能用交流频道发。昵称、设备 ID、同步账号等本机身份不会出现在分享码里；WebDAV 参数不含「同步标识」，影视站参数不含账号密码，这两项导入后仍保留本机自己的。", tv);

        addButton("分享本机设置", v -> chooseItems());
        addButton("导入设置", v -> chooseImport());
        addButton("浏览器辅助录入（显示二维码）", v -> showLanQr());

        qrTip = new TextView(this);
        qrTip.setText("提示：分享码较长时用「复制」或浏览器录入页粘贴，二维码只适合短码。");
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
                .setPositiveButton("生成分享码", (d, w) -> {
                    List<String> picked = new ArrayList<>();
                    for (int i = 1; i < items.length; i++) if (checked[i]) picked.add(keys.get(i - 1));
                    if (picked.isEmpty()) {
                        Notify.show("请至少勾选一项");
                        return;
                    }
                    generate(picked);
                }).create();
        dialog.show();
    }

    private void generate(List<String> keys) {
        Task.execute(() -> {
            ShareCode.EncodeResult r = ShareCode.encodeDetailed(keys);
            App.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                if (!r.ok || r.code.isEmpty()) {
                    Notify.show("TOO_LARGE".equals(r.code) ? "内容超过本地分享上限，请分开生成" : "生成分享码失败，请重试");
                    return;
                }
                lastCode = r.code;
                showResult(r, keys.size());
            });
        });
    }

    private void showResult(ShareCode.EncodeResult r, int count) {
        String code = r.code;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(16);
        box.setPadding(pad, pad, pad, pad);

        TextView info = new TextView(this);
        info.setText("已打包 " + count + " 项，分享码长度 " + code.length() + " 字符。内容已加密，只有本 APP 能解开。");
        info.setTextColor(Color.WHITE);
        info.setTextSize(14);
        box.addView(info);

        if (r.chatTooLarge) {
            TextView big = new TextView(this);
            big.setText(overLimitTip(r));
            big.setTextColor(0xFFFFCC80);
            big.setTextSize(13);
            big.setPadding(0, dp(10), 0, 0);
            box.addView(big);
        }

        Bitmap bitmap = code.length() <= 1800 ? QrHelper.encode(code, 640) : null;
        if (bitmap != null) {
            ImageView qr = new ImageView(this);
            qr.setImageBitmap(bitmap);
            qr.setAdjustViewBounds(true);
            int size = dp(220);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(size, size);
            lp.gravity = Gravity.CENTER_HORIZONTAL;
            lp.topMargin = dp(12);
            box.addView(qr, lp);
        } else {
            TextView tip = new TextView(this);
            tip.setText("分享码较长，二维码装不下。请点「复制」，或让对方用浏览器辅助录入页粘贴。");
            tip.setTextColor(0xFFFFCC80);
            tip.setTextSize(13);
            tip.setPadding(0, dp(12), 0, 0);
            box.addView(tip);
        }

        TextView text = new TextView(this);
        text.setText(code);
        text.setTextColor(0xFFBBBBBB);
        text.setTextSize(11);
        text.setTextIsSelectable(true);
        text.setPadding(0, dp(12), 0, 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(box);
        MaterialAlertDialogBuilder builder = new MaterialAlertDialogBuilder(this)
                .setTitle("分享码已生成")
                .setView(sv)
                .setNegativeButton("关闭", null)
                .setPositiveButton("复制分享码", (d, w) -> copy(code));
        if (!r.chatTooLarge) builder.setNeutralButton("发到交流…", (d, w) -> chooseChatChannel(code));
        builder.show();
    }

    /** 超长时给具体是哪几项占空间，不再笼统一句「勾选太多」 */
    private String overLimitTip(ShareCode.EncodeResult r) {
        StringBuilder sb = new StringBuilder("这串码超过交流通道上限（约 96KB），仍可复制或让对方用浏览器辅助录入页粘贴；发到交流不可用。\n占空间最多的几项：");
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
        if (n == 0) sb.append("\n（无法细算，可试着分开生成）");
        sb.append("\n想发到交流，就分两次生成、每次少勾几项。");
        return sb.toString();
    }

    /**
     * 「发到交流」先选频道（马先生 12-17：原来直接发到当前频道，没得选）。
     * 口径照 ChatManager.showShareChannelDialog：当前频道 + 已加入列表去重，
     * 用 setItems 让 TV 遥控器方向键移焦点、确定键即选中即发送。
     */
    private void chooseChatChannel(String code) {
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
                    .setItems(items, (d, which) -> sendToChat(chs.get(which), code))
                    .setNegativeButton("取消", null)
                    .show();
        } catch (Exception ignored) {
        }
    }

    private void copy(String code) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("share", code));
            Toast.makeText(this, "已复制分享码", Toast.LENGTH_SHORT).show();
        } catch (Exception ignored) {
            Notify.show("复制失败，请长按文本手动复制");
        }
    }

    private void sendToChat(String channel, String code) {
        // 断线时 sendSettingShare 不会插本地占位、也不会投递；旧版无条件弹「已发到当前交流频道」，
        // 用户以为发出去了、对方却收不到。按本次发送结果给准确反馈（频道名是用户刚选的，明确回给他）。
        ChatManager.SendResult r = ChatManager.get().sendSettingShare(channel, "设置分享码", code);
        if (r.ok) Toast.makeText(this, "已发到频道：" + channel, Toast.LENGTH_SHORT).show();
        else Toast.makeText(this, "OFFLINE".equals(r.code) ? "交流服务器未连接，未发送，请检查网络后重试"
                : "发送失败，请检查交流服务器连接后重试", Toast.LENGTH_LONG).show();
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
