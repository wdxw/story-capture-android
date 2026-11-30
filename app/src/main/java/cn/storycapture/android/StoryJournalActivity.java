package cn.storycapture.android;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.database.SQLException;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.io.File;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class StoryJournalActivity extends Activity {
    private static final int PICK_COVER = 1;
    private static final int TITLE_LIMIT = 120;
    private static final String DRAFT_TITLE = "draftTitle";
    private static final String DRAFT_BODY = "draftBody";

    private enum Page { TAGS, TAG, EDIT_TAG, EDIT_ANALYSIS }

    private StoryJournalStore store;
    private Ui.Colors colors;
    private Page page = Page.TAGS;
    private long tagId;
    private long analysisId;
    private byte[] draftCover;
    private byte[] savedCover;
    private CompletableFuture<byte[]> coverImport;
    private LinearLayout root;
    private LinearLayout screen;
    private EditText titleEditor;
    private EditText analysisEditor;
    private ImageView coverPreview;
    private TextView coverButton;
    private TextView saveButton;
    private String savedTitle;
    private String savedAnalysis;
    private String draftTitle;
    private String draftBody;
    private boolean refreshTagOnResume;

    static Intent draftIntent(Context context, String title, String body) {
        return new Intent(context, StoryJournalActivity.class).putExtra(DRAFT_TITLE, title).putExtra(DRAFT_BODY, body);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        store = new StoryJournalStore(this);
        colors = Ui.colors(this);
        if (state != null) {
            page = Page.values()[state.getInt("page")];
            tagId = state.getLong("tag");
            analysisId = state.getLong("analysis");
            draftCover = state.getByteArray("cover");
            draftTitle = state.getString(DRAFT_TITLE);
            draftBody = state.getString(DRAFT_BODY);
            refreshTagOnResume = state.getBoolean("refreshTag");
        } else {
            draftTitle = getIntent().getStringExtra(DRAFT_TITLE);
            draftBody = getIntent().getStringExtra(DRAFT_BODY);
        }
        render();
        if (coverPreview != null && getLastNonConfigurationInstance() instanceof CoverJob job) {
            watchCover(job.result());
        }
    }

    private record CoverJob(CompletableFuture<byte[]> result) {}

    @Override protected void onResume() {
        super.onResume();
        if (refreshTagOnResume && page == Page.TAG) {
            refreshTagOnResume = false;
            render();
        }
    }

    @Override
    public Object onRetainNonConfigurationInstance() {
        return coverImport == null ? null : new CoverJob(coverImport);
    }

    @Override
    protected void onSaveInstanceState(Bundle state) {
        state.putInt("page", page.ordinal());
        state.putLong("tag", tagId);
        state.putLong("analysis", analysisId);
        state.putByteArray("cover", draftCover);
        state.putString(DRAFT_TITLE, draftTitle);
        state.putString(DRAFT_BODY, draftBody);
        state.putBoolean("refreshTag", refreshTagOnResume);
        super.onSaveInstanceState(state);
    }

    @Override
    protected void onDestroy() {
        store.close();
        super.onDestroy();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        goBack();
    }

    private void goBack() {
        switch (page) {
            case TAGS -> finish();
            case TAG -> open(Page.TAGS, 0, 0);
            case EDIT_TAG -> leaveEditor(tagId == 0 ? Page.TAGS : Page.TAG);
            case EDIT_ANALYSIS -> leaveEditor(draftBody == null ? Page.TAG : Page.TAGS);
        }
    }

    private void leaveEditor(Page destination) {
        Runnable leave = () -> open(destination, tagId, 0);
        boolean changed = titleEditor != null && (!savedTitle.contentEquals(titleEditor.getText())
                || draftCover != null || coverImport != null
                || (analysisEditor != null && !savedAnalysis.contentEquals(analysisEditor.getText())));
        if (!changed) {
            leave.run();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("放弃尚未保存的改动？")
                .setNegativeButton("继续编辑", null)
                .setPositiveButton("放弃改动", (dialog, which) -> leave.run())
                .show();
    }

    private void open(Page next, long tag, long analysis) {
        if (titleEditor != null) {
            getSystemService(InputMethodManager.class).hideSoftInputFromWindow(titleEditor.getWindowToken(), 0);
        }
        page = next;
        tagId = tag;
        analysisId = analysis;
        draftCover = null;
        coverImport = null;
        render();
    }

    private void render() {
        titleEditor = null;
        analysisEditor = null;
        coverPreview = null;
        buildScreen();
        try {
            if (page == Page.TAGS) {
                showTags();
                return;
            }
            StoryJournalStore.Tag tag = tagId == 0 ? null : store.tag(tagId);
            if (tag == null && (tagId != 0 || page != Page.EDIT_TAG)) {
                open(Page.TAGS, 0, 0);
                return;
            }
            switch (page) {
                case TAG -> showTag(tag);
                case EDIT_TAG -> editTag(tag);
                case EDIT_ANALYSIS -> editAnalysis();
                case TAGS -> throw new IllegalStateException("Unexpected tag list");
            }
        } catch (SQLException error) {
            Log.w("StoryJournal", "Could not read story journal", error);
            screen.removeAllViews();
            heading("剧情标签", "返回", this::goBack);
            add(screen, label("暂时无法读取剧情记录。", 15, false), 18);
            add(screen, Ui.action(this, "重试", true, this::render), 10);
        }
    }

    private void buildScreen() {
        root = column();
        root.setBackgroundColor(colors.background());
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.journal_scroll);
        scroll.setFillViewport(true);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        screen = column();
        screen.setFocusableInTouchMode(true);
        int padding = Ui.dp(this, 22);
        screen.setPadding(padding, padding, padding, padding);
        scroll.addView(screen);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(root);
    }

    private void showTags() {
        heading(draftBody == null ? "剧情标签" : "选择剧情标签",
                draftBody == null ? "返回截图" : "返回解析", this::goBack);
        add(screen, Ui.action(this, "新建标签", true, () -> open(Page.EDIT_TAG, 0, 0)), 18);
        List<StoryJournalStore.Tag> tags = store.tags();
        if (tags.isEmpty()) add(screen, label("新建一个标签，保存这部作品的剧情解析。", 15, false), 18);
        for (StoryJournalStore.Tag tag : tags) {
            LinearLayout row = panel(new LinearLayout(this));
            row.setGravity(Gravity.CENTER_VERTICAL);
            ImageView cover = coverView();
            showCover(cover, tag.cover(), 2);
            int side = Ui.dp(this, 72);
            row.addView(cover, new LinearLayout.LayoutParams(side, side));
            LinearLayout text = column();
            LinearLayout.LayoutParams space = new LinearLayout.LayoutParams(0, -2, 1);
            space.setMarginStart(Ui.dp(this, 14));
            row.addView(text, space);
            TextView name = label(tag.name(), 18, true);
            limitLines(name, 2);
            text.addView(name);
            add(text, label(tag.recordCount() + " 条剧情解析", 14, false), 4);
            clickable(row, () -> open(draftBody == null ? Page.TAG : Page.EDIT_ANALYSIS, tag.id(), 0));
            add(screen, row, 12);
        }
    }

    private void showTag(StoryJournalStore.Tag tag) {
        heading(tag.name(), "返回标签", this::goBack);
        if (tag.cover() != null) {
            ImageView cover = coverView();
            cover.setScaleType(ImageView.ScaleType.FIT_CENTER);
            showCover(cover, tag.cover(), 1);
            add(screen, cover, Ui.dp(this, 166), 14);
        }
        add(screen, Ui.action(this, "AI 剧情解析", true, () -> chooseRecording(tag.id())), 16);
        actions("编辑标签", () -> open(Page.EDIT_TAG, tag.id(), 0),
                "新建剧情解析", () -> open(Page.EDIT_ANALYSIS, tag.id(), 0));

        try (StoryChatStore chats = new StoryChatStore(this)) {
            chats.archiveToTag(this, store, tag.id());
        } catch (SQLException error) {
            add(screen, label("部分 AI 回复等待保存，重新打开标签可重试。", 14, false), 12);
        }

        List<StoryJournalStore.Analysis> entries = store.analyses(tag.id());
        if (entries.isEmpty()) add(screen, label("还没有记录，可以粘贴 AI 的解析或写下自己的理解。", 15, false), 18);
        for (StoryJournalStore.Analysis entry : entries) {
            LinearLayout row = panel(column());
            TextView title = label(entry.title(), 18, true);
            limitLines(title, 2);
            row.addView(title);
            TextView excerpt = label(entry.body().trim(), 14, false);
            limitLines(excerpt, 3);
            add(row, excerpt, 6);
            clickable(row, () -> open(Page.EDIT_ANALYSIS, tag.id(), entry.id()));
            add(screen, row, 12);
        }
    }

    private void chooseRecording(long tag) {
        List<File> recordings = new SessionStore(this).sessions();
        if (recordings.isEmpty()) { startTagChat(tag, null); return; }
        String[] labels = new String[recordings.size() + 1];
        labels[0] = "仅文字对话";
        for (int i = 0; i < recordings.size(); i++) labels[i + 1] = SessionStore.title(recordings.get(i).getName());
        new AlertDialog.Builder(this).setTitle("选择剧情素材")
                .setItems(labels, (dialog, which) -> startTagChat(tag,
                        which == 0 ? null : recordings.get(which - 1).getName()))
                .setNegativeButton("取消", null).show();
    }

    private void startTagChat(long tag, String session) {
        refreshTagOnResume = true;
        startActivity(StoryGenerationActivity.forTag(this, tag, session));
    }

    private void editTag(StoryJournalStore.Tag tag) {
        heading(tag == null ? "新建标签" : "编辑标签", "返回", this::goBack);
        savedTitle = tag == null ? "" : tag.name();
        savedCover = tag == null ? null : tag.cover();
        titleEditor = editor(R.id.journal_title, "标签名称", savedTitle, TITLE_LIMIT, false);
        add(screen, titleEditor, 18);
        coverPreview = coverView();
        coverPreview.setScaleType(ImageView.ScaleType.FIT_CENTER);
        coverPreview.setContentDescription("标签封面预览");
        add(screen, coverPreview, Ui.dp(this, 180), 12);
        coverButton = Ui.action(this, "导入封面", false, this::pickCover);
        add(screen, coverButton, 10);
        saveButton = Ui.action(this, "保存标签", true, this::saveTag);
        editorFooter(saveButton);
        updateCover();
    }

    private void editAnalysis() {
        StoryJournalStore.Analysis entry = analysisId == 0 ? null : store.analysis(tagId, analysisId);
        if (analysisId != 0 && entry == null) {
            open(Page.TAG, tagId, 0);
            return;
        }
        heading(entry == null ? "新建剧情解析" : "剧情解析", "返回", this::goBack);
        savedTitle = entry == null ? "" : entry.title();
        savedAnalysis = entry == null ? "" : entry.body();
        titleEditor = editor(R.id.journal_title, "标题（可选）",
                draftTitle == null ? savedTitle : draftTitle, TITLE_LIMIT, false);
        add(screen, titleEditor, 18);
        analysisEditor = editor(R.id.journal_analysis, "输入或粘贴剧情解析",
                draftBody == null ? savedAnalysis : draftBody, StoryApi.MAX_ANALYSIS, true);
        if (StoryDiagramMarkup.blocks(analysisEditor.getText().toString()).stream().anyMatch(StoryDiagramMarkup.Block::diagram)) {
            add(screen, Ui.action(this, "预览流程图", false, this::showDiagrams), 10);
        }
        add(screen, analysisEditor, 10);
        editorFooter(Ui.action(this, "保存解析", true, this::saveAnalysis));
    }

    private void showDiagrams() {
        List<StoryDiagramMarkup.Block> charts = new java.util.ArrayList<>();
        for (StoryDiagramMarkup.Block block : StoryDiagramMarkup.blocks(analysisEditor.getText().toString())) {
            if (block.diagram()) charts.add(block);
        }
        if (charts.isEmpty()) { message("当前正文里没有完整的 Mermaid 流程图。"); return; }
        if (charts.size() == 1) { startActivity(StoryDiagramActivity.preview(this, charts.get(0).text())); return; }
        String[] options = new String[charts.size()];
        for (int i = 0; i < options.length; i++) options[i] = getString(R.string.chat_diagram_number, i + 1);
        new AlertDialog.Builder(this).setTitle("选择流程图").setItems(options, (dialog, which) ->
                startActivity(StoryDiagramActivity.preview(this, charts.get(which).text()))).show();
    }

    private void saveTag() {
        String name = titleEditor.getText().toString().trim();
        if (name.isEmpty()) {
            titleEditor.setError("请输入标签名称");
            return;
        }
        if (coverImport != null) return;
        try {
            long id = store.saveTag(tagId, name, draftCover);
            open(draftBody == null ? Page.TAG : Page.EDIT_ANALYSIS, id, 0);
        } catch (SQLException error) {
            saveFailed(error);
        }
    }

    private void saveAnalysis() {
        String title = titleEditor.getText().toString().trim();
        String body = analysisEditor.getText().toString();
        if (body.trim().isEmpty()) {
            analysisEditor.setError("请输入剧情解析");
            return;
        }
        try {
            store.saveAnalysis(tagId, analysisId, title.isEmpty() ? "剧情解析" : title, body);
            draftTitle = null;
            draftBody = null;
            open(Page.TAG, tagId, 0);
        } catch (SQLException error) {
            saveFailed(error);
        }
    }

    private void saveFailed(SQLException error) {
        Log.w("StoryJournal", "Could not save story journal", error);
        message("保存失败，请检查设备剩余空间后重试。");
    }

    @SuppressWarnings("deprecation")
    private void pickCover() {
        try {
            startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT)
                    .addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), PICK_COVER);
        } catch (ActivityNotFoundException error) {
            message("此设备没有可用的图片选择器。");
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != PICK_COVER || result != RESULT_OK || data == null || coverPreview == null) return;
        Uri image = data.getData();
        if (image == null) return;
        var resolver = getApplicationContext().getContentResolver();
        watchCover(CompletableFuture.supplyAsync(() -> {
            try {
                return JournalCover.importImage(resolver, image);
            } catch (IOException error) {
                throw new CompletionException(error);
            }
        }));
    }

    private void watchCover(CompletableFuture<byte[]> request) {
        coverImport = request;
        updateCover();
        request.whenComplete((image, failure) -> runOnUiThread(() -> {
            if (isDestroyed() || isFinishing() || request != coverImport) return;
            coverImport = null;
            if (failure == null) draftCover = image;
            else message("这张图片无法导入，请选择另一张。");
            updateCover();
        }));
    }

    private void updateCover() {
        byte[] image = draftCover == null ? savedCover : draftCover;
        showCover(coverPreview, image, 1);
        coverPreview.setVisibility(image == null ? View.GONE : View.VISIBLE);
        coverButton.setText(coverImport != null ? "正在导入封面…" : image == null ? "导入封面" : "更换封面");
        coverButton.setEnabled(coverImport == null);
        saveButton.setEnabled(coverImport == null);
    }

    private ImageView coverView() {
        ImageView cover = new ImageView(this);
        cover.setBackground(Ui.box(this, colors.background(), 12, colors.border()));
        cover.setClipToOutline(true);
        cover.setScaleType(ImageView.ScaleType.CENTER_CROP);
        return cover;
    }

    private void showCover(ImageView view, byte[] image, int sample) {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = sample;
        view.setImageBitmap(image == null ? null : BitmapFactory.decodeByteArray(image, 0, image.length, options));
    }

    private EditText editor(int id, String hint, String text, int limit, boolean multiline) {
        EditText editor = new EditText(this);
        editor.setId(id);
        editor.setHint(hint);
        editor.setTextSize(16);
        editor.setTextColor(colors.ink());
        editor.setHintTextColor(colors.muted());
        editor.setBackground(Ui.box(this, colors.panel(), 14, colors.border()));
        int pad = Ui.dp(this, 14);
        editor.setPadding(pad, pad, pad, pad);
        editor.setFilters(new InputFilter[]{new InputFilter.LengthFilter(limit)});
        if (multiline) {
            editor.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                    | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
            editor.setGravity(Gravity.TOP | Gravity.START);
            editor.setMinLines(6);
        } else {
            editor.setSingleLine(true);
        }
        editor.setText(text);
        return editor;
    }

    private void heading(String title, String back, Runnable navigate) {
        screen.addView(Ui.action(this, back, false, navigate), new LinearLayout.LayoutParams(-2, -2));
        TextView heading = label(title, 30, true);
        if (Build.VERSION.SDK_INT >= 28) heading.setAccessibilityHeading(true);
        add(screen, heading, 14);
    }

    private void editorFooter(View action) {
        LinearLayout footer = column();
        int side = Ui.dp(this, 22);
        footer.setPadding(side, Ui.dp(this, 10), side, Ui.dp(this, 12));
        footer.setBackgroundColor(colors.panel());
        footer.addView(action, new LinearLayout.LayoutParams(-1, -2));
        root.addView(footer, new LinearLayout.LayoutParams(-1, -2));
    }

    private void actions(String secondary, Runnable secondaryAction, String primary, Runnable primaryAction) {
        LinearLayout row = new LinearLayout(this);
        row.addView(Ui.action(this, secondary, false, secondaryAction), new LinearLayout.LayoutParams(0, -2, 1));
        LinearLayout.LayoutParams end = new LinearLayout.LayoutParams(0, -2, 1);
        end.setMarginStart(Ui.dp(this, 10));
        row.addView(Ui.action(this, primary, true, primaryAction), end);
        add(screen, row, 16);
    }

    private TextView label(String text, int size, boolean bold) {
        return Ui.label(this, text, size, bold ? colors.ink() : colors.muted(), bold);
    }

    private static void limitLines(TextView text, int lines) {
        text.setMaxLines(lines);
        text.setEllipsize(TextUtils.TruncateAt.END);
    }

    private void clickable(View view, Runnable action) {
        view.setFocusable(true);
        view.setOnClickListener(clicked -> action.run());
    }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout panel(LinearLayout view) {
        view.setBackground(Ui.box(this, colors.panel(), 18, colors.border()));
        int padding = Ui.dp(this, 14);
        view.setPadding(padding, padding, padding, padding);
        return view;
    }

    private void add(LinearLayout parent, View view, int margin) {
        add(parent, view, -2, margin);
    }

    private void add(LinearLayout parent, View view, int height, int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, height);
        params.topMargin = Ui.dp(this, margin);
        parent.addView(view, params);
    }

    private void message(String text) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show();
    }
}
