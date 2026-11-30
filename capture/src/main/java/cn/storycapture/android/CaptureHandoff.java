package cn.storycapture.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.text.InputType;
import android.view.Gravity;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

final class CaptureHandoff {
    private static final int BATCH_SIZE = 12;
    private static final String PROMPT_KEY = "storyAnalysisPrompt";
    private static final String DEFAULT_PROMPT = "请按截图文件名的编号顺序阅读这段游戏剧情。"
            + "用中文概括事件经过，梳理人物关系、关键线索和伏笔，并标出关键判断对应的截图编号。"
            + "把对白明确表达的信息和你的推测分开。文字看不清或缺少前情时，请指出具体位置。";

    static String prompt(SharedPreferences preferences) {
        return preferences.getString(PROMPT_KEY, DEFAULT_PROMPT);
    }

    static void editPrompt(Activity activity, SharedPreferences preferences) {
        EditText editor = new EditText(activity);
        editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        editor.setGravity(Gravity.TOP | Gravity.START);
        editor.setMinLines(4);
        editor.setMaxLines(9);
        editor.setText(prompt(preferences));
        editor.setSelection(editor.length());
        FrameLayout content = new FrameLayout(activity);
        int padding = Ui.dp(activity, 20);
        content.setPadding(padding, Ui.dp(activity, 8), padding, 0);
        content.addView(editor, new FrameLayout.LayoutParams(-1, -2));
        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle("剧情解析提示词")
                .setView(content)
                .setNeutralButton("恢复默认", null)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", null)
                .create();
        dialog.setOnShowListener(opened -> {
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(view -> {
                editor.setText(DEFAULT_PROMPT);
                editor.setSelection(editor.length());
            });
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
                String value = editor.getText().toString();
                if (value.trim().isEmpty()) {
                    editor.setError("请输入提示词");
                    return;
                }
                preferences.edit().putString(PROMPT_KEY, value).apply();
                dialog.dismiss();
                message(activity, "已保存剧情解析提示词");
            });
        });
        dialog.show();
    }

    static void share(Activity activity, String session, List<File> frames, String prompt) {
        ArrayList<File> files = new ArrayList<>(frames);
        if (files.isEmpty()) return;
        if (files.size() <= BATCH_SIZE) {
            send(activity, session, files, prompt);
            return;
        }
        String[] batches = new String[(files.size() + BATCH_SIZE - 1) / BATCH_SIZE];
        for (int i = 0; i < batches.length; i++) {
            int first = i * BATCH_SIZE;
            batches[i] = "第 " + (first + 1) + "–" + Math.min(files.size(), first + BATCH_SIZE) + " 张";
        }
        new AlertDialog.Builder(activity)
                .setTitle("选择一批截图")
                .setItems(batches, (dialog, index) -> {
                    int first = index * BATCH_SIZE;
                    send(activity, session, files.subList(first, Math.min(files.size(), first + BATCH_SIZE)), prompt);
                })
                .show();
    }

    private static void send(Activity activity, String session, List<File> files, String prompt) {
        ArrayList<Uri> uris = new ArrayList<>();
        for (File file : files) uris.add(ScreenshotDocuments.uri(activity, session, file));
        boolean multiple = uris.size() > 1;
        Intent share = new Intent(multiple ? Intent.ACTION_SEND_MULTIPLE : Intent.ACTION_SEND);
        share.setType("image/png");
        if (multiple) share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
        else share.putExtra(Intent.EXTRA_STREAM, uris.get(0));
        ClipData data = ClipData.newUri(activity.getContentResolver(), "对白截图", uris.get(0));
        for (int i = 1; i < uris.size(); i++) data.addItem(new ClipData.Item(uris.get(i)));
        share.setClipData(data);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        share.putExtra(Intent.EXTRA_TEXT, prompt);
        activity.startActivity(Intent.createChooser(share, "分享对白截图"));
    }

    static void openChatGpt(Activity activity, String prompt) {
        ClipboardManager clipboard = activity.getSystemService(ClipboardManager.class);
        clipboard.setPrimaryClip(ClipData.newPlainText("剧情解析提示词", prompt));
        Intent chat = activity.getPackageManager().getLaunchIntentForPackage("com.openai.chatgpt");
        message(activity, chat == null ? "已复制提示词。手机上未找到 ChatGPT 应用。" : "已复制剧情解析提示词");
        if (chat != null) activity.startActivity(chat);
    }

    static void writeArchive(Activity activity, Uri destination, List<File> frames, String prompt) {
        new Thread(() -> {
            try (OutputStream output = activity.getContentResolver().openOutputStream(destination, "wt")) {
                if (output == null) throw new IOException("Missing destination stream");
                try (ZipOutputStream zip = new ZipOutputStream(output)) {
                    for (File file : frames) {
                        zip.putNextEntry(new ZipEntry(file.getName()));
                        Files.copy(file.toPath(), zip);
                        zip.closeEntry();
                    }
                    zip.putNextEntry(new ZipEntry("剧情解析提示词.txt"));
                    zip.write(prompt.getBytes(StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
                activity.runOnUiThread(() -> message(activity, "已导出 " + frames.size() + " 张截图和剧情解析提示词"));
            } catch (IOException | RuntimeException error) {
                activity.runOnUiThread(() -> message(activity, "导出失败，请检查空间或选择其他位置。"));
            }
        }, "story-zip-export").start();
    }

    private static void message(Activity activity, String text) {
        Toast.makeText(activity, text, Toast.LENGTH_LONG).show();
    }
}
