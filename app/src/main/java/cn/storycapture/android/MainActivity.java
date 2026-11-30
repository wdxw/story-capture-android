package cn.storycapture.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.BitmapFactory;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class MainActivity extends Activity {
    private static final int REQUEST_CAPTURE = 1;
    private static final int REQUEST_EXPORT = 2;
    private static final String STITCH_SIZE = "longImageGroupSize";
    private static final int DEFAULT_STITCH_SIZE = 10;
    private SessionStore store;
    private Ui.Colors colors;
    private String selected;
    private String pendingArchive;
    private int previewIndex;
    private List<File> images = Collections.emptyList();
    private TextView captureButton;
    private TextView captureStatus;
    private LinearLayout results;
    private StitchJob stitching;

    private record StitchJob(String session, CompletableFuture<Integer> result) {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new SessionStore(this);
        colors = Ui.colors(this);
        if (state == null) readSession(getIntent());
        else {
            selected = state.getString("selected");
            pendingArchive = state.getString("pendingArchive");
            previewIndex = state.getInt("previewIndex");
        }
        buildScreen();
        if (getLastNonConfigurationInstance() instanceof StitchJob job) watchStitch(job);
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return stitching;
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        readSession(intent);
        refresh();
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putString("selected", selected);
        state.putString("pendingArchive", pendingArchive);
        state.putInt("previewIndex", previewIndex);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    private void readSession(Intent intent) {
        String requested = intent.getStringExtra(CaptureService.EXTRA_SESSION);
        if (store.session(requested) != null) selected = requested;
        previewIndex = 0;
    }

    private void buildScreen() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(colors.background());
        if (Build.VERSION.SDK_INT >= 30) getWindow().setDecorFitsSystemWindows(false);
        scroll.setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            }
            return insets;
        });
        LinearLayout screen = column();
        screen.setPadding(Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 22), Ui.dp(this, 28));
        scroll.addView(screen);
        setContentView(scroll);

        TextView title = Ui.label(this, getString(R.string.app_name), 34, colors.ink(), true);
        screen.addView(title);
        TextView subtitle = Ui.label(this, "框选游戏里的对白区域，翻页时自动保存。", 15, colors.muted(), false);
        add(screen, subtitle, 4);
        add(screen, Ui.action(this, "剧情标签", false,
                () -> startActivity(new Intent(this, StoryJournalActivity.class))), 14);

        LinearLayout card = panel();
        add(screen, card, 22);
        captureStatus = Ui.label(this, "", 14, colors.muted(), false);
        card.addView(captureStatus);
        captureButton = Ui.action(this, "", true, this::toggleCapture);
        add(card, captureButton, 14);
        add(card, Ui.action(this, "编辑剧情解析提示词", false, this::editPrompt), 8);
        add(card, Ui.action(this, "API 设置", false,
                () -> startActivity(new Intent(this, StoryApiSettingsActivity.class))), 8);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        add(screen, header, 24);
        TextView saved = Ui.label(this, "已保存的截图", 22, colors.ink(), true);
        header.addView(saved, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(Ui.action(this, "历史", false, this::selectSession));
        results = column();
        add(screen, results, 12);
    }

    private void refresh() {
        if (captureButton == null) return;
        if (CaptureService.isRunning()) {
            captureButton.setText("停止录制");
            captureStatus.setText("返回游戏，在悬浮按钮中框选对白或查看录制进度。");
        } else if (!Settings.canDrawOverlays(this)) {
            captureButton.setText("允许悬浮窗");
            captureStatus.setText("首次使用，请允许在其他应用上层显示。");
        } else {
            captureButton.setText("开启录制");
            captureStatus.setText("授权屏幕录制后切回游戏，点击「框选对白」。");
        }

        List<File> sessions = store.sessions();
        if (selected == null && !sessions.isEmpty()) selected = sessions.get(0).getName();
        images = store.images(selected);
        previewIndex = Math.min(previewIndex, Math.max(0, images.size() - 1));
        drawResults();
    }

    private void drawResults() {
        results.removeAllViews();
        LinearLayout card = panel();
        results.addView(card);
        if (images.isEmpty()) {
            String empty = selected == null ? "选定对白区域后，截图会显示在这里。" : "这次录制还没有保存截图。";
            card.addView(Ui.label(this, empty, 15, colors.muted(), false));
            return;
        }
        card.addView(Ui.label(this, images.size() + " 张截图", 19, colors.ink(), true));
        add(card, Ui.label(this, SessionStore.title(selected), 13, colors.muted(), false), 2);

        ImageView preview = new ImageView(this);
        preview.setBackground(Ui.box(this, colors.background(), 10, colors.border()));
        preview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        File file = images.get(previewIndex);
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (bounds.outWidth / options.inSampleSize > 1200
                || bounds.outHeight / options.inSampleSize > 800) {
            options.inSampleSize *= 2;
        }
        preview.setImageBitmap(BitmapFactory.decodeFile(file.getPath(), options));
        preview.setContentDescription("截图 " + file.getName());
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(-1, Ui.dp(this, 132));
        previewParams.topMargin = Ui.dp(this, 12);
        card.addView(preview, previewParams);

        LinearLayout navigation = new LinearLayout(this);
        navigation.setGravity(Gravity.CENTER_VERTICAL);
        add(card, navigation, 8);
        TextView back = Ui.action(this, "上一张", false, () -> changePreview(-1));
        TextView next = Ui.action(this, "下一张", false, () -> changePreview(1));
        setAvailable(back, previewIndex > 0);
        setAvailable(next, previewIndex + 1 < images.size());
        navigation.addView(back);
        TextView position = Ui.label(this, (previewIndex + 1) + " / " + images.size(), 14, colors.muted(), false);
        position.setGravity(Gravity.CENTER);
        navigation.addView(position, new LinearLayout.LayoutParams(0, -2, 1));
        navigation.addView(next);

        add(card, Ui.action(this, "在 App 内解析", true, this::openGeneration), 18);
        TextView stitchButton = Ui.action(this, stitching == null ? "拼接长图" : "正在拼接长图…",
                false, this::requestStitch);
        setAvailable(stitchButton, stitching == null);
        add(card, stitchButton, 8);
        List<File> batches = store.stitchBatches(selected);
        if (!batches.isEmpty()) {
            List<File> longImages = store.stitchedImages(batches.get(0));
            String session = selected;
            add(card, Ui.action(this, "分享长图（" + longImages.size() + " 张）", false,
                    () -> CaptureHandoff.share(this, session, longImages, currentPrompt())), 8);
        }
        add(card, Ui.action(this, "批量分享截图", true, this::chooseShareBatch), 8);
        add(card, Ui.action(this, "复制提示词并打开 ChatGPT", false, this::openChatGpt), 8);
        add(card, Ui.action(this, "导出 ZIP", false, this::requestArchive), 8);
        add(card, Ui.label(this, "在 Codex 聊天的附件菜单里，选择「文件」，再打开「对白截图」。",
                13, colors.muted(), false), 12);
    }

    private void changePreview(int step) {
        int requested = previewIndex + step;
        if (requested < 0 || requested >= images.size()) return;
        previewIndex = requested;
        drawResults();
    }

    private void selectSession() {
        List<File> sessions = store.sessions();
        if (sessions.isEmpty()) {
            message("还没有保存过截图");
            return;
        }
        String[] choices = new String[sessions.size()];
        for (int i = 0; i < choices.length; i++) {
            String id = sessions.get(i).getName();
            choices[i] = SessionStore.title(id) + "  ·  " + store.images(id).size() + " 张";
        }
        new AlertDialog.Builder(this)
                .setTitle("录制历史")
                .setItems(choices, (dialog, index) -> {
                    selected = sessions.get(index).getName();
                    previewIndex = 0;
                    refresh();
                })
                .show();
    }

    @SuppressWarnings("deprecation")
    private void toggleCapture() {
        if (CaptureService.isRunning()) {
            startService(new Intent(this, CaptureService.class)
                    .setAction(CaptureService.ACTION_STOP)
                    .putExtra(CaptureService.EXTRA_SHOW_RESULTS, true));
            captureButton.setText("正在停止…");
            return;
        }
        if (!Settings.canDrawOverlays(this)) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException error) {
                message("请在系统设置中为「对白截图」允许悬浮窗。");
            }
            return;
        }
        MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
        Intent request = Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
                : manager.createScreenCaptureIntent();
        startActivityForResult(request, REQUEST_CAPTURE);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code == REQUEST_CAPTURE && result == RESULT_OK && data != null) {
            Intent start = new Intent(this, CaptureService.class)
                    .setAction(CaptureService.ACTION_START)
                    .putExtra(CaptureService.EXTRA_RESULT, result)
                    .putExtra(CaptureService.EXTRA_DATA, data);
            try {
                startForegroundService(start);
                selected = null;
                moveTaskToBack(true);
            } catch (RuntimeException error) {
                message("无法开启录制，请在应用内重新授权。");
            }
        } else if (code == REQUEST_EXPORT) {
            String archive = pendingArchive;
            pendingArchive = null;
            if (result == RESULT_OK && data != null && data.getData() != null && archive != null) {
                writeArchive(data.getData(), archive);
            }
        }
    }

    private void chooseShareBatch() {
        CaptureHandoff.share(this, selected, images, currentPrompt());
    }

    private void requestStitch() {
        if (stitching != null || images.isEmpty()) return;
        String session = selected;
        List<File> frames = new ArrayList<>(images);
        var preferences = getPreferences(MODE_PRIVATE);
        LinearLayout content = column();
        int padding = Ui.dp(this, 24);
        content.setPadding(padding, Ui.dp(this, 8), padding, 0);
        content.addView(Ui.label(this, "共 " + frames.size() + " 张截图，最后一组不足时也会拼成一张。",
                15, colors.muted(), false));
        EditText editor = new EditText(this);
        editor.setInputType(InputType.TYPE_CLASS_NUMBER);
        editor.setSingleLine(true);
        editor.setHint("每张长图的截图数量");
        editor.setContentDescription("每张长图的截图数量");
        editor.setText(String.valueOf(preferences.getInt(STITCH_SIZE, DEFAULT_STITCH_SIZE)));
        editor.setSelectAllOnFocus(true);
        add(content, editor, 8);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("每张长图拼接几张？")
                .setView(content)
                .setNegativeButton("取消", null)
                .setPositiveButton("生成长图", null)
                .create();
        dialog.setOnShowListener(opened -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(view -> {
                    int size;
                    try {
                        size = Integer.parseInt(editor.getText().toString().trim());
                    } catch (NumberFormatException error) {
                        size = 0;
                    }
                    if (size < 1 || size > LongImageStitcher.MAX_GROUP_SIZE) {
                        editor.setError("请输入 1 到 " + LongImageStitcher.MAX_GROUP_SIZE + " 之间的整数");
                        return;
                    }
                    int groupSize = size;
                    preferences.edit().putInt(STITCH_SIZE, groupSize).apply();
                    dialog.dismiss();
                    SessionStore source = store;
                    watchStitch(new StitchJob(session, CompletableFuture.supplyAsync(() -> {
                        try {
                            return LongImageStitcher.stitch(source, session, frames, groupSize);
                        } catch (IOException error) {
                            throw new CompletionException(error);
                        }
                    })));
                    drawResults();
                }));
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE);
        editor.requestFocus();
        dialog.show();
    }

    private void watchStitch(StitchJob job) {
        stitching = job;
        job.result().whenComplete((count, failure) -> runOnUiThread(() -> {
            if (isDestroyed() || isFinishing() || stitching != job) return;
            stitching = null;
            if (failure == null) {
                ScreenshotDocuments.onImageSaved(this, job.session());
                message("已生成 " + count + " 张长图");
            } else {
                Log.w("StoryCapture", "Could not stitch screenshots", failure);
                message("拼接失败，请检查剩余空间、原图，或减少每张长图的截图数量。");
            }
            refresh();
        }));
    }

    private String currentPrompt() {
        return CaptureHandoff.prompt(getPreferences(MODE_PRIVATE));
    }

    private void editPrompt() {
        CaptureHandoff.editPrompt(this, getPreferences(MODE_PRIVATE));
    }

    private void openChatGpt() {
        CaptureHandoff.openChatGpt(this, currentPrompt());
    }

    private void openGeneration() {
        startActivity(new Intent(this, StoryGenerationActivity.class)
                .putExtra(CaptureService.EXTRA_SESSION, selected)
                .putExtra(StoryGenerationActivity.EXTRA_PROMPT, currentPrompt()));
    }

    @SuppressWarnings("deprecation")
    private void requestArchive() {
        pendingArchive = selected;
        Intent create = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "story-" + selected.substring(0, 15) + ".zip");
        startActivityForResult(create, REQUEST_EXPORT);
    }

    private void writeArchive(Uri destination, String session) {
        CaptureHandoff.writeArchive(this, destination, store.images(session), currentPrompt());
    }

    private void message(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout panel() {
        LinearLayout layout = column();
        layout.setBackground(Ui.box(this, colors.panel(), 18, colors.border()));
        int padding = Ui.dp(this, 16);
        layout.setPadding(padding, padding, padding, padding);
        return layout;
    }

    private void add(LinearLayout column, View child, int margin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = Ui.dp(this, margin);
        column.addView(child, layout);
    }

    private static void setAvailable(TextView control, boolean available) {
        control.setEnabled(available);
        control.setAlpha(available ? 1f : 0.45f);
    }
}
