package cn.storycapture.android;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.TextView;

import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class StoryApiSettingsActivity extends StoryAiActivity {
    private static final int IMPORT_KEY = 1;
    private StoryApiSettings settings;
    private StoryApi.Protocol protocol;
    private final EnumMap<StoryApi.Protocol, Draft> drafts = new EnumMap<>(StoryApi.Protocol.class);
    private TextView protocolButton;
    private EditText address;
    private EditText key;
    private EditText model;
    private EditText workspace;
    private TextView workspaceLabel;
    private TextView fetch;
    private TextView save;
    private TextView clear;
    private TextView importKey;
    private TextView status;
    private Pending pending;

    private record Result(List<String> models, String key) {}
    private record Pending(String status, CompletableFuture<Result> result) {}
    private record Draft(String address, String key, String model, String workspace) {}
    private record Retained(EnumMap<StoryApi.Protocol, Draft> drafts, Pending pending) {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        settings = new StoryApiSettings(this);
        buildForm("API 设置");
        Retained retained = getLastNonConfigurationInstance() instanceof Retained draft ? draft : null;
        if (retained != null) drafts.putAll(retained.drafts());
        protocol = settings.activeProtocol();
        if (state != null) protocol = StoryApi.Protocol.valueOf(state.getString("protocol", protocol.name()));

        add(label("接口格式", 15), 18);
        protocolButton = Ui.action(this, protocol.label, false, this::chooseProtocol);
        add(protocolButton, 6);

        add(label("HTTPS API 地址", 15), 14);
        address = field(R.id.ai_address, "", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI, false);
        add(address, 5);

        add(label("API 密钥", 15), 14);
        key = field(R.id.ai_key, "输入或粘贴密钥", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, false);
        key.setSaveEnabled(false);
        key.setImportantForAutofill(EditText.IMPORTANT_FOR_AUTOFILL_NO);
        key.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        add(key, 5);
        importKey = Ui.action(this, "从 TXT 导入密钥", false, this::chooseKey);
        add(importKey, 8);

        workspaceLabel = label("Anthropic 工作区 ID（可选）", 15);
        add(workspaceLabel, 14);
        workspace = field(R.id.ai_workspace, "wrkspc_…", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false);
        add(workspace, 5);

        add(label("模型 ID", 15), 14);
        model = field(R.id.ai_model, "从列表选择或手动填写", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS, false);
        add(model, 5);
        fetch = Ui.action(this, "拉取并选择模型", false, this::fetchModels);
        add(fetch, 8);
        add(label("解析截图时，请选择支持图片输入的模型。", 14), 8);
        status = label("", 14);
        status.setAccessibilityLiveRegion(TextView.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(status, 10);
        save = Ui.action(this, "保存 API 设置", true, this::saveSettings);
        add(save, 8);
        clear = Ui.action(this, "清除已保存的密钥", false, this::forget);
        add(clear, 8);
        loadProtocol();
        updateControls();
        if (retained != null && retained.pending() != null) watch(retained.pending());
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        drafts.put(protocol, currentDraft());
        return new Retained(drafts, pending);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("protocol", protocol.name());
        super.onSaveInstanceState(state);
    }

    private Draft currentDraft() { return new Draft(value(address), value(key), value(model), value(workspace)); }

    private void chooseProtocol() {
        StoryApi.Protocol[] choices = StoryApi.Protocol.values();
        new AlertDialog.Builder(this).setTitle("选择接口格式")
                .setSingleChoiceItems(new String[]{choices[0].label, choices[1].label}, protocol.ordinal(), (dialog, which) -> {
                    if (protocol != choices[which]) {
                        drafts.put(protocol, currentDraft());
                        protocol = choices[which];
                        loadProtocol();
                        status.setText("");
                        updateControls();
                    }
                    dialog.dismiss();
                }).setNegativeButton("取消", null).show();
    }

    private void loadProtocol() {
        StoryApi.Endpoint saved = settings.endpoint(protocol);
        Draft draft = drafts.get(protocol);
        if (draft == null) draft = new Draft(saved.base(), "", settings.model(protocol), saved.workspace());
        protocolButton.setText(protocol.label);
        address.setHint(protocol.defaultBase);
        address.setText(draft.address());
        key.setText(draft.key());
        model.setText(draft.model());
        workspace.setText(draft.workspace());
        int visible = protocol == StoryApi.Protocol.ANTHROPIC ? View.VISIBLE : View.GONE;
        workspace.setVisibility(visible);
        workspaceLabel.setVisibility(visible);
        updateKeyHint();
    }

    private StoryApi.Endpoint enteredEndpoint() {
        String workspaceId = protocol == StoryApi.Protocol.ANTHROPIC ? StoryApi.validateWorkspace(value(workspace)) : "";
        return new StoryApi.Endpoint(protocol, StoryApi.normalizeBase(protocol, value(address)), workspaceId);
    }

    private void updateKeyHint() {
        key.setHint(settings.hasKey(protocol) ? "已保存密钥，留空保留" : "输入或粘贴密钥");
    }

    private void updateControls() {
        boolean idle = pending == null;
        for (TextView view : new TextView[]{protocolButton, address, key, model, workspace, fetch, save, importKey}) view.setEnabled(idle);
        clear.setEnabled(idle && settings.hasKey(protocol));
    }

    private void fetchModels() {
        try {
            StoryApi.Endpoint endpoint = enteredEndpoint();
            String secret = settings.resolveKey(endpoint, value(key));
            dismissKeyboard();
            watch(new Pending("正在读取模型列表…", CompletableFuture.supplyAsync(() -> {
                try {
                    return new Result(StoryApi.models(endpoint, secret), null);
                } catch (IOException error) {
                    throw new CompletionException(error);
                }
            })));
        } catch (IOException | IllegalArgumentException error) {
            status.setText(error.getMessage());
        }
    }

    private void chooseModel(List<String> choices) {
        if (choices.isEmpty()) {
            status.setText(R.string.ai_no_models);
            return;
        }
        status.setText(getString(R.string.ai_model_count, choices.size()));
        new AlertDialog.Builder(this)
                .setTitle("选择模型")
                .setSingleChoiceItems(choices.toArray(new String[0]), choices.indexOf(value(model).trim()), (dialog, index) -> {
                    model.setText(choices.get(index));
                    dialog.dismiss();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void saveSettings() {
        try {
            settings.save(enteredEndpoint(), StoryApi.validateModel(value(model)), value(key));
            dismissKeyboard();
            key.setText("");
            finish();
        } catch (IOException | IllegalArgumentException error) {
            status.setText(error.getMessage());
        }
    }

    private void forget() {
        new AlertDialog.Builder(this)
                .setTitle("清除已保存的密钥？")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除密钥", (dialog, which) -> {
                    try {
                        settings.forgetKey(protocol);
                        key.setText("");
                        updateKeyHint();
                        updateControls();
                        status.setText("已清除密钥。");
                    } catch (IOException error) {
                        status.setText(error.getMessage());
                    }
                }).show();
    }

    @SuppressWarnings("deprecation")
    private void chooseKey() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("text/plain"), IMPORT_KEY);
        } catch (ActivityNotFoundException error) {
            status.setText("此设备没有文本文件选择器，可以直接粘贴密钥。");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != IMPORT_KEY || result != RESULT_OK || data == null || data.getData() == null) return;
        var uri = data.getData();
        var resolver = getApplicationContext().getContentResolver();
        watch(new Pending("正在读取密钥文件…", CompletableFuture.supplyAsync(() -> {
            try (InputStream input = resolver.openInputStream(uri)) {
                if (input == null) throw new IOException("无法读取所选密钥文件。");
                return new Result(null, StoryApi.validateKey(StoryApi.readText(input, 16_384)));
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        })));
    }

    private void watch(Pending request) {
        pending = request;
        status.setText(request.status());
        updateControls();
        request.result().whenComplete((result, failure) -> runOnUiThread(() -> {
            if (isDestroyed() || isFinishing() || pending != request) return;
            pending = null;
            updateControls();
            if (failure != null) status.setText(StoryApi.failureMessage(failure));
            else if (result.models() != null) chooseModel(result.models());
            else {
                key.setText(result.key());
                status.setText("密钥已导入，保存设置后即可使用。");
            }
        }));
    }
}
