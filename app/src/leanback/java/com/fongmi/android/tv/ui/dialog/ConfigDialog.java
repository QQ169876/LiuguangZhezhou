package com.fongmi.android.tv.ui.dialog;

import android.app.Activity;
import android.content.Intent;
import android.text.TextUtils;
import android.view.View;
import android.view.inputmethod.EditorInfo;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.fragment.app.FragmentActivity;
import androidx.viewbinding.ViewBinding;

import com.fongmi.android.tv.R;
import com.fongmi.android.tv.api.config.LiveConfig;
import com.fongmi.android.tv.api.config.VodConfig;
import com.fongmi.android.tv.setting.AiSetting;
import com.fongmi.android.tv.api.config.WallConfig;
import com.fongmi.android.tv.bean.Config;
import com.fongmi.android.tv.chat.ChatConfig;
import com.fongmi.android.tv.databinding.DialogConfigBinding;
import com.fongmi.android.tv.event.ServerEvent;
import com.fongmi.android.tv.impl.ConfigListener;
import com.fongmi.android.tv.server.Server;
import com.fongmi.android.tv.ui.custom.CustomTextListener;
import com.fongmi.android.tv.utils.FileChooser;
import com.fongmi.android.tv.utils.QRCode;
import com.fongmi.android.tv.utils.ResUtil;
import com.fongmi.android.tv.utils.Shortcut;
import com.github.catvod.utils.Path;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import org.greenrobot.eventbus.EventBus;
import org.greenrobot.eventbus.Subscribe;
import org.greenrobot.eventbus.ThreadMode;

public class ConfigDialog extends BaseAlertDialog {

    private DialogConfigBinding binding;
    private boolean append = true;
    private boolean edit;
    private String url;
    private int type;

    public static ConfigDialog create() {
        return new ConfigDialog();
    }

    public ConfigDialog vod() {
        type = 0;
        return this;
    }

    public ConfigDialog live() {
        type = 1;
        return this;
    }

    public ConfigDialog wall() {
        type = 2;
        return this;
    }

    public ConfigDialog edit() {
        edit = true;
        return this;
    }

    public void show(FragmentActivity activity) {
        show(activity.getSupportFragmentManager(), null);
    }

    @Override
    protected ViewBinding getBinding() {
        return binding = DialogConfigBinding.inflate(getLayoutInflater());
    }

    @Override
    protected MaterialAlertDialogBuilder getBuilder() {
        return builder().setView(getBinding().getRoot());
    }

    @Override
    protected void initView() {
        binding.text.setText(url = getUrl());
        binding.text.setSelection(TextUtils.isEmpty(url) ? 0 : url.length());
        binding.positive.setText(edit ? R.string.dialog_edit : R.string.dialog_positive);
        binding.code.setImageBitmap(QRCode.getBitmap(Server.get().getAddress(4), 200, 0));
        binding.info.setText(ResUtil.getString(R.string.push_info, Server.get().getAddress()).replace("\uff0c", "\n"));
    }

    @Override
    protected void initEvent() {
        binding.choose.setOnClickListener(this::onChoose);
        binding.positive.setOnClickListener(this::onPositive);
        binding.negative.setOnClickListener(this::onNegative);
        binding.text.addTextChangedListener(new CustomTextListener() {
            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                detect(s.toString());
            }
        });
        binding.text.setOnEditorActionListener((textView, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_DONE) binding.positive.performClick();
            return true;
        });
    }

    private String shortcut(String text) {
        return Shortcut.parse(type, text);
    }

    private String getUrl() {
        // 新装的机器还没落库，getUrl() 会返回 null，之前在这里直接 isEmpty() 就是崩溃点
        String url = switch (type) {
            case 0 -> VodConfig.getUrl();
            case 1 -> LiveConfig.getUrl();
            case 2 -> WallConfig.getUrl();
            default -> "";
        };
        if (url == null) url = "";
        return url;
    }

    private void onChoose(View view) {
        FileChooser.from(launcher).show();
    }

    private void detect(String s) {
        if (append && "h".equalsIgnoreCase(s)) {
            append = false;
            binding.text.append("ttp://");
        } else if (append && "f".equalsIgnoreCase(s)) {
            append = false;
            binding.text.append("ile://");
        } else if (append && "a".equalsIgnoreCase(s)) {
            append = false;
            binding.text.append("ssets://");
        } else if (s.length() > 1) {
            append = false;
        } else if (s.isEmpty()) {
            append = true;
        }
    }

    private void onPositive(View view) {
        String raw = binding.text.getText().toString().trim();
        String text = shortcut(raw);
        String name = binding.name.getText().toString().trim();
        Shortcut.moon(raw); // 快捷码顺带把影视站网址带上
        carryChat(raw); // 快捷码对应的交流服务器地址（远端 kuaijie.json 的 chat 字段）
        markInsider(raw); // 快捷码录进来的算自己人：内置大模型放行，并把智能识别打开
        if (edit) Config.find(url, type).url(text).update();
        if (text.isEmpty()) Config.delete(url, type);
        if (name.isEmpty()) ((ConfigListener) requireActivity()).setConfig(Config.find(text, type));
        else ((ConfigListener) requireActivity()).setConfig(Config.find(text, name, type));
        carryLive(raw);
        dismiss();
    }

    /**
     * 快捷码本来是「一键把这台机器配好」用的：影视站网址捎带上了，直播源也捎带成直接源。
     * 源列表里旧的那份还在，随时能切回去，所以这里一律覆盖，不看直播源原来是空的还是有别的。
     */
    private void carryLive(String raw) {
        if (type == 1 || !Shortcut.isCode(raw)) return;
        FragmentActivity activity = requireActivity();
        if (activity == null || activity.isFinishing()) return;
        ((ConfigListener) activity).setConfig(Config.find(Shortcut.live(raw), 1)); // 直播源按远程配置走，不再写死 DIRECT
    }

    /**
     * 交流服务器地址只在录入快捷码时从远端配置匹配填入（马先生 2026-12-14）：
     * APP 默认安装交流模块地址为空，普通用户不填快捷码就不会连交流服务器。
     * 远端没配 chat 就不动用户已设的。
     */
    private void carryChat(String raw) {
        String address = Shortcut.chat(raw);
        if (!address.isEmpty()) ChatConfig.server(address);
    }

    private void onNegative(View view) {
        dismiss();
    }

    @Subscribe(threadMode = ThreadMode.MAIN)
    public void onServerEvent(ServerEvent event) {
        if (event.type() != ServerEvent.Type.SETTING) return;
        binding.name.setText(event.name());
        binding.text.setText(event.text());
        binding.text.setSelection(binding.text.getText().length());
    }

    @Override
    public void onStart() {
        super.onStart();
        setWidth(0.55f);
        EventBus.getDefault().register(this);
    }

    @Override
    public void onStop() {
        super.onStop();
        EventBus.getDefault().unregister(this);
    }

    private final ActivityResultLauncher<Intent> launcher = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
        if (result.getResultCode() != Activity.RESULT_OK || result.getData() == null || result.getData().getData() == null) return;
        ((ConfigListener) requireActivity()).setConfig(Config.find("file:/" + FileChooser.getPathFromUri(result.getData().getData()).replace(Path.rootPath(), ""), type));
        dismiss();
    });

    /**
     * 快捷码录进来的：这是自己人（马先生 2026-11-03 定）—— 内置那两条大模型放行，
     * 并**顺手把智能识别打开**（新装的默认是关的）。标记走账号同步，别的设备同步到它也能用内置的。
     * ⚠️ 520 除外（马先生 2026-12-14 定）：520 不再自动匹配那两条内置大模型，
     * 只有 521 / 6669 才按自己人处理。520 的点播源、直播源、影视站网址照旧带，不受影响。
     */
    private void markInsider(String raw) {
        if (!Shortcut.isCode(raw)) return;
        if ("520".equals(raw == null ? "" : raw.trim())) return;
        AiSetting.putInsider(true);
        AiSetting.putEnabled(true);
    }
}