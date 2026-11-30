package cn.storycapture.android;

import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.database.SQLException;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.widget.ArrayAdapter;
import android.widget.AdapterView;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;

public final class StoryGenerationActivity extends StoryAiActivity {
    static final String EXTRA_PROMPT = "story_ai_prompt";
    private static final String EXTRA_TAG = "story_ai_tag";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refreshReply = this::refreshReply;
    private StoryApiSettings settings;
    private SessionStore captures;
    private StoryChatStore history;
    private String session;
    private long tagId;
    private String tagName;
    private StoryChatStore.Chat chat;
    private StoryChatStore.Images images;
    private List<StoryChatStore.Reply> replies = Collections.emptyList();
    private StoryChatStore.Reply unsaved;
    private boolean high;
    private Pending pending;
    private ScrollView scroll;
    private LinearLayout feed;
    private LinearLayout savedFeed;
    private LinearLayout currentFeed;
    private int renderedTurns;
    private TextView provider;
    private TextView conversationMenu;
    private TextView effort;
    private TextView attachment;
    private TextView status;
    private TextView action;
    private TextView live;
    private EditText composer;

    private record Pending(StoryApi.Endpoint endpoint, StoryChatStore.Images images, String question,
                           String model, boolean high, StoryApi.ReplyControl control, StringBuffer text,
                           CompletableFuture<StoryApi.Generation> result) {}

    static Intent forTag(Context context, long tagId, String session) {
        Intent launch = new Intent(context, StoryGenerationActivity.class)
                .putExtra(EXTRA_TAG, tagId).putExtra(CaptureService.EXTRA_SESSION, session);
        if (session != null) launch.putExtra(EXTRA_PROMPT,
                CaptureHandoff.prompt(context.getSharedPreferences("MainActivity", MODE_PRIVATE)));
        return launch;
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        tagId = getIntent().getLongExtra(EXTRA_TAG, 0);
        session = getIntent().getStringExtra(CaptureService.EXTRA_SESSION);
        captures = new SessionStore(this);
        if (session == null && tagId > 0) session = "";
        else if (captures.session(session) == null) { finish(); return; }
        if (tagId > 0) {
            try (StoryJournalStore journal = new StoryJournalStore(this)) {
                StoryJournalStore.Tag tag = journal.tag(tagId);
                if (tag == null) { finish(); return; }
                tagName = tag.name();
            } catch (SQLException error) {
                Toast.makeText(this, "无法打开当前剧情标签。", Toast.LENGTH_LONG).show();
                finish();
                return;
            }
        }
        settings = new StoryApiSettings(this);
        history = new StoryChatStore(this);
        high = getPreferences(MODE_PRIVATE).getBoolean("highThinking", false);
        try {
            chat = state == null ? history.latest(session, tagId) : history.chat(session, tagId, state.getLong("chat"));
            if (chat != null) replies = history.replies(chat.id());
        } catch (SQLException error) {
            historyFailure();
        }
        images = chat == null ? defaultImages() : chat.images();
        if (state != null && chat == null && state.containsKey("images")) {
            images = new StoryChatStore.Images(state.getString("batch"), state.getString("images", ""),
                    state.getString("imageLabel", "仅文字"));
        }
        buildChat();
        if (state != null) setStatus(state.getString("status", ""));
        if (tagId > 0 && !archiveTagReplies()) setStatus("部分回复等待保存到标签。");
        renderFeed();
        if (getLastNonConfigurationInstance() instanceof Pending work) watch(work);
    }

    @Override protected void onResume() {
        super.onResume();
        if (provider != null) updateProvider();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        if (images != null) {
            state.putLong("chat", chat == null ? 0 : chat.id());
            state.putString("batch", images.batch());
            state.putString("images", images.names());
            state.putString("imageLabel", images.label());
            if (pending == null) state.putString("status", status.getText().toString());
        }
        super.onSaveInstanceState(state);
    }

    @Override public Object onRetainNonConfigurationInstance() { return pending; }

    @Override protected void onDestroy() {
        ui.removeCallbacks(refreshReply);
        if (savedFeed != null) clearFeed(savedFeed);
        if (currentFeed != null) clearFeed(currentFeed);
        if (isFinishing() && pending != null) pending.control().stop();
        if (history != null) history.close();
        super.onDestroy();
    }

    @Override @SuppressWarnings("deprecation") public void onBackPressed() {
        if (pending == null) {
            super.onBackPressed();
        } else {
            new AlertDialog.Builder(this).setTitle("停止当前回复并离开？")
                    .setMessage("已保存的对话会留在本机，本轮正在生成的内容将丢弃。")
                    .setNegativeButton("继续等待", null)
                    .setPositiveButton("停止并离开", (dialog, which) -> finish()).show();
        }
    }

    private void buildChat() {
        colors = Ui.colors(this);
        LinearLayout root = column();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(colors.background());
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        LinearLayout header = column();
        header.setPadding(dp(14), dp(8), dp(14), dp(8));
        header.setBackgroundColor(colors.panel());
        LinearLayout top = row();
        top.addView(Ui.action(this, "返回", false, this::onBackPressed));
        TextView title = Ui.label(this, "AI 剧情解析", 23, colors.ink(), true);
        title.setGravity(Gravity.CENTER);
        top.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        conversationMenu = Ui.action(this, "对话", false, this::showConversationMenu);
        top.addView(conversationMenu);
        header.addView(top);

        LinearLayout details = row();
        provider = label("", 14);
        provider.setMaxLines(2);
        provider.setEllipsize(TextUtils.TruncateAt.END);
        provider.setPadding(dp(6), 0, dp(8), 0);
        provider.setOnClickListener(view -> openSettings());
        details.addView(provider, new LinearLayout.LayoutParams(0, -2, 1));
        effort = Ui.action(this, "", false, this::chooseEffort);
        details.addView(effort);
        put(header, details, 6);
        if (tagName != null) {
            TextView destination = label(getString(R.string.chat_tag_destination, tagName), 13);
            destination.setMaxLines(1);
            destination.setEllipsize(TextUtils.TruncateAt.END);
            destination.setPadding(dp(6), 0, 0, 0);
            put(header, destination, 6);
        }
        root.addView(header);

        scroll = new ScrollView(this);
        scroll.setId(R.id.ai_scroll);
        scroll.setFillViewport(true);
        feed = column();
        feed.setPadding(dp(16), dp(16), dp(16), dp(22));
        savedFeed = column();
        currentFeed = column();
        feed.addView(savedFeed);
        feed.addView(currentFeed);
        scroll.addView(feed);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        LinearLayout footer = column();
        footer.setPadding(dp(14), dp(8), dp(14), dp(12));
        footer.setBackgroundColor(colors.panel());
        status = label("", 13);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setVisibility(View.GONE);
        put(footer, status, 0);
        composer = field(R.id.ai_prompt, "输入剧情问题或继续追问", chat == null ? openingPrompt() : "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true);
        composer.setGravity(Gravity.TOP | Gravity.START);
        composer.setMinLines(1);
        composer.setMaxLines(4);
        composer.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        composer.setFilters(new InputFilter[]{new InputFilter.LengthFilter(StoryApi.MAX_PROMPT)});
        put(footer, composer, 6);
        LinearLayout controls = row();
        attachment = Ui.action(this, "", false, this::chooseImages);
        LinearLayout.LayoutParams attachLayout = new LinearLayout.LayoutParams(0, -2, 1);
        attachLayout.setMarginEnd(dp(10));
        controls.addView(attachment, attachLayout);
        action = Ui.action(this, "发送", true, this::sendOrStop);
        action.setMinWidth(dp(96));
        controls.addView(action);
        put(footer, controls, 8);
        root.addView(footer);
        setContentView(root);
        updateProvider();
        updateControls();
    }

    private String openingPrompt() {
        String prompt = getIntent().getStringExtra(EXTRA_PROMPT);
        return prompt == null ? "" : prompt;
    }

    private void updateProvider() {
        StoryApi.Protocol protocol = settings.activeProtocol();
        StoryApi.Endpoint endpoint = settings.endpoint(protocol);
        provider.setText(settings.hasKey(protocol) && !settings.model(protocol).isEmpty()
                ? getString(R.string.ai_provider, protocol.label, URI.create(endpoint.base()).getAuthority(), settings.model(protocol))
                : getString(R.string.ai_unconfigured));
    }

    private void chooseEffort() {
        new AlertDialog.Builder(this).setTitle("思考强度")
                .setSingleChoiceItems(new String[]{"模型默认", "高思考"}, high ? 1 : 0, (dialog, which) -> {
                    high = which == 1;
                    getPreferences(MODE_PRIVATE).edit().putBoolean("highThinking", high).apply();
                    updateControls();
                    dialog.dismiss();
                }).setNegativeButton("取消", null).show();
    }

    private void showConversationMenu() {
        new AlertDialog.Builder(this).setTitle("剧情对话")
                .setItems(new String[]{"新对话", "对话历史", "API 设置"}, (dialog, item) -> {
                    switch (item) {
                        case 0 -> switchChat(null);
                        case 1 -> chooseChat();
                        case 2 -> openSettings();
                    }
                }).show();
    }

    private void openSettings() {
        if (pending != null) return;
        dismissKeyboard();
        startActivity(new Intent(this, StoryApiSettingsActivity.class));
    }

    private void chooseChat() {
        try {
            List<StoryChatStore.Chat> items = history.chats(session, tagId);
            if (items.isEmpty()) { setStatus("这次录制还没有已保存的对话。"); return; }
            String[] labels = new String[items.size()];
            for (int i = 0; i < labels.length; i++) labels[i] = items.get(i).title();
            new AlertDialog.Builder(this).setTitle("对话历史")
                    .setItems(labels, (dialog, which) -> switchChat(items.get(which))).show();
        } catch (SQLException error) {
            historyFailure();
        }
    }

    private void switchChat(StoryChatStore.Chat destination) {
        if (pending != null) return;
        try {
            List<StoryChatStore.Reply> loaded = destination == null ? Collections.emptyList() : history.replies(destination.id());
            chat = destination;
            replies = loaded;
            unsaved = null;
            clearFeed(savedFeed);
            renderedTurns = 0;
            images = chat == null ? defaultImages() : chat.images();
            composer.setText(chat == null ? openingPrompt() : "");
            composer.clearFocus();
            setStatus(tagId > 0 && !archiveTagReplies() ? "部分回复等待保存到标签。" : "");
            renderFeed();
            updateControls();
        } catch (SQLException error) {
            historyFailure();
        }
    }

    private void historyFailure() {
        Toast.makeText(this, "无法读取对话历史。", Toast.LENGTH_LONG).show();
    }

    private StoryChatStore.Images defaultImages() {
        List<File> files = captures.images(session);
        return files.isEmpty() ? textOnly() : selectImages(null, files, 1, Math.min(files.size(), StoryApi.MAX_IMAGES));
    }

    private StoryChatStore.Images textOnly() { return new StoryChatStore.Images(null, "", "仅文字"); }

    private StoryChatStore.Images selectImages(String batch, List<File> files, int first, int last) {
        ArrayList<String> names = new ArrayList<>();
        for (int i = first - 1; i < last; i++) names.add(files.get(i).getName());
        return new StoryChatStore.Images(batch, String.join(",", names),
                getString(R.string.chat_image_label, batch == null ? "原图" : "长图", first, last));
    }

    private void chooseImages() {
        if (chat != null || pending != null) return;
        dismissKeyboard();
        List<File> original = captures.images(session);
        List<File> batches = captures.stitchBatches(session);
        File latest = batches.isEmpty() ? null : batches.get(0);
        List<File> longImages = latest == null ? Collections.emptyList() : captures.stitchedImages(latest);
        boolean hasLong = !longImages.isEmpty();
        int textChoice = hasLong ? 2 : 1;
        List<String> names = hasLong ? java.util.Arrays.asList("原始截图", "最新一组长图", "仅文字")
                : java.util.Arrays.asList("原始截图", "仅文字");
        LinearLayout content = column();
        content.setPadding(dp(22), dp(8), dp(22), 0);
        Spinner source = new Spinner(this);
        ArrayAdapter<String> options = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, names);
        options.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        source.setAdapter(options);
        put(content, source, 0);
        TextView hint = label("", 14);
        put(content, hint, 10);
        LinearLayout range = row();
        EditText start = field(R.id.ai_first, "起始序号", "", InputType.TYPE_CLASS_NUMBER, false);
        EditText end = field(R.id.ai_last, "结束序号", "", InputType.TYPE_CLASS_NUMBER, false);
        start.setContentDescription("起始序号");
        end.setContentDescription("结束序号");
        range.addView(start, new LinearLayout.LayoutParams(0, -2, 1));
        TextView divider = label("到", 15);
        divider.setPadding(dp(8), 0, dp(8), 0);
        range.addView(divider);
        range.addView(end, new LinearLayout.LayoutParams(0, -2, 1));
        put(content, range, 8);
        source.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                boolean text = position == textChoice;
                range.setVisibility(text ? View.GONE : View.VISIBLE);
                if (text) { hint.setText(R.string.chat_text_only); return; }
                List<File> files = position == 0 ? original : longImages;
                String batch = position == 0 ? null : latest.getName();
                hint.setText(getString(R.string.ai_range, files.size(), StoryApi.MAX_IMAGES, StoryApi.MAX_IMAGE_MIB));
                int first = 1;
                int last = Math.min(files.size(), StoryApi.MAX_IMAGES);
                List<String> selected = images.files();
                if (!selected.isEmpty() && java.util.Objects.equals(batch, images.batch())) {
                    int from = indexOf(files, selected.get(0));
                    int to = indexOf(files, selected.get(selected.size() - 1));
                    if (from >= 0 && to >= from) { first = from + 1; last = to + 1; }
                }
                start.setText(String.valueOf(first));
                end.setText(String.valueOf(last));
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        boolean latestSelected = hasLong && latest.getName().equals(images.batch());
        source.setSelection(images.names().isEmpty() ? textChoice : latestSelected ? 1 : 0);
        AlertDialog dialog = new AlertDialog.Builder(this).setTitle("选择对话图片")
                .setView(content).setNegativeButton("取消", null).setPositiveButton("确认", null).create();
        dialog.setOnShowListener(open -> dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(view -> {
            int selectedSource = source.getSelectedItemPosition();
            if (selectedSource == textChoice) {
                images = textOnly();
            } else {
                List<File> files = selectedSource == 0 ? original : longImages;
                int first;
                int last;
                try { first = Integer.parseInt(value(start).trim()); last = Integer.parseInt(value(end).trim()); }
                catch (NumberFormatException error) { start.setError("请输入起止序号"); return; }
                if (first < 1 || last < first || last > files.size() || last - first >= StoryApi.MAX_IMAGES) {
                    end.setError(getString(R.string.ai_invalid_range, files.size(), StoryApi.MAX_IMAGES));
                    return;
                }
                images = selectImages(selectedSource == 0 ? null : latest.getName(), files, first, last);
            }
            updateControls();
            dialog.dismiss();
        }));
        dialog.show();
    }

    private static int indexOf(List<File> files, String name) {
        for (int i = 0; i < files.size(); i++) if (name.equals(files.get(i).getName())) return i;
        return -1;
    }

    private List<File> resolveImages() throws IOException {
        ArrayList<File> files = new ArrayList<>();
        for (String name : images.files()) {
            File image = images.batch() == null ? captures.image(session, name)
                    : captures.stitchedImage(session, images.batch(), name);
            if (image == null || !image.isFile()) throw new IOException("关联图片已找不到，请新建对话并重新选择。");
            files.add(image);
        }
        return files;
    }

    private void sendOrStop() {
        if (pending != null) {
            Pending work = pending;
            work.control().stop();
            String received = work.text().toString();
            if (received.trim().isEmpty()) work.result().completeExceptionally(new IOException("已停止回复。"));
            else work.result().complete(new StoryApi.Generation(received, true));
            return;
        }
        StoryApi.Protocol protocol = settings.activeProtocol();
        String model = settings.model(protocol);
        if (!settings.hasKey(protocol) || model.isEmpty()) { setStatus(getString(R.string.ai_unconfigured)); return; }
        StoryApi.Endpoint endpoint = settings.endpoint(protocol);
        if (chat != null && !chat.endpoint().equals(endpoint)) {
            setStatus("API 服务已切换。可切回原服务继续，或新建对话。");
            return;
        }
        String question = value(composer).trim();
        if (question.isEmpty() || question.length() > StoryApi.MAX_PROMPT) {
            composer.setError(getString(R.string.ai_invalid_prompt, StoryApi.MAX_PROMPT));
            return;
        }
        try {
            List<File> files = resolveImages();
            String key = settings.resolveKey(endpoint, "");
            List<StoryApi.Turn> context = new ArrayList<>();
            for (StoryChatStore.Reply reply : replies) context.add(new StoryApi.Turn(reply.question(), reply.answer()));
            boolean thinkHigh = high;
            var control = new StoryApi.ReplyControl();
            var text = new StringBuffer();
            dismissKeyboard();
            composer.setText("");
            unsaved = null;
            watch(new Pending(endpoint, images, question, model, thinkHigh, control, text,
                    CompletableFuture.supplyAsync(() -> {
                        try { return StoryApi.chat(endpoint, key, model, context, question, files, thinkHigh, control, text::append); }
                        catch (IOException error) { throw new CompletionException(error); }
                    })));
        } catch (IOException | IllegalArgumentException error) {
            setStatus(error.getMessage());
        }
    }

    private void watch(Pending work) {
        pending = work;
        setStatus("");
        renderFeed();
        updateControls();
        ui.post(refreshReply);
        work.result().whenComplete((response, failure) -> runOnUiThread(() -> {
            if (isDestroyed() || isFinishing() || pending != work) return;
            pending = null;
            ui.removeCallbacks(refreshReply);
            if (failure != null) {
                composer.setText(work.question());
                setStatus(work.control().stopped() ? "已停止，可以修改消息后重发。" : StoryApi.failureMessage(failure));
            } else {
                StoryChatStore.Reply reply = new StoryChatStore.Reply(work.question(), response.text(), work.model(),
                        work.high(), response.incomplete() || work.control().stopped());
                try {
                    chat = history.append(session, tagId, chat, work.endpoint(), work.images(), replies.size(), reply);
                    ArrayList<StoryChatStore.Reply> updated = new ArrayList<>(replies);
                    updated.add(reply);
                    replies = updated;
                    if (tagId > 0) {
                        setStatus(archiveTagReplies() ? (reply.incomplete() ? "已将收到的部分回复存入当前标签。" : "已自动保存到当前标签。")
                                : "回复已保存在对话中，重新打开标签时会再尝试归档。");
                    } else {
                        setStatus(reply.incomplete() ? "本轮保留了已收到的回复。" : "");
                    }
                } catch (SQLException error) {
                    unsaved = reply;
                    setStatus("这条回复未写入对话历史，可先复制或存入剧情标签。");
                }
            }
            renderFeed();
            updateControls();
        }));
    }

    private boolean archiveTagReplies() {
        try (StoryJournalStore journal = new StoryJournalStore(this)) {
            history.archiveToTag(this, journal, tagId);
            return true;
        } catch (SQLException error) {
            return false;
        }
    }

    private void refreshReply() {
        if (pending == null || live == null) return;
        String current = pending.text().toString();
        if (!current.isEmpty() && !current.contentEquals(live.getText())) {
            boolean atEnd = feed.getBottom() - scroll.getHeight() - scroll.getScrollY() <= dp(90);
            live.setText(current);
            if (atEnd) showLatest();
        }
        ui.postDelayed(refreshReply, 120);
    }

    private void renderFeed() {
        clearFeed(currentFeed);
        live = null;
        if (replies.isEmpty() && pending == null && unsaved == null) {
            put(currentFeed, Ui.label(this, session.isEmpty() ? "聊聊这段剧情" : "从截图聊起", 25, colors.ink(), true), 14);
            put(currentFeed, label("可以追问人物关系、伏笔或剧情走向，也可以请 AI 用流程图梳理分支。", 16), 10);
        }
        while (renderedTurns < replies.size()) {
            addTurn(savedFeed, replies.get(renderedTurns), renderedTurns + 1, true);
            renderedTurns++;
        }
        if (unsaved != null) addTurn(currentFeed, unsaved, renderedTurns + 1, false);
        if (pending != null) {
            bubble(currentFeed, true, "你", pending.question(), replies.isEmpty() ? images.label() : null, false, null);
            live = bubble(currentFeed, false, pending.model(), pending.high() ? "正在高强度思考…" : "正在等待模型回复…",
                    null, false, null);
        }
        showLatest();
    }

    private static void clearFeed(LinearLayout group) {
        ArrayList<StoryDiagramView> charts = new ArrayList<>();
        findDiagrams(group, charts);
        group.removeAllViews();
        for (StoryDiagramView chart : charts) {
            if (chart.getParent() instanceof ViewGroup parent) parent.removeView(chart);
            chart.destroy();
        }
    }

    private static void findDiagrams(View view, List<StoryDiagramView> charts) {
        if (view instanceof StoryDiagramView chart) charts.add(chart);
        else if (view instanceof ViewGroup group) {
            for (int i = 0; i < group.getChildCount(); i++) findDiagrams(group.getChildAt(i), charts);
        }
    }

    private void addTurn(LinearLayout group, StoryChatStore.Reply reply, int number, boolean saved) {
        bubble(group, true, "你", reply.question(), number == 1 ? images.label() : null, false, null);
        String detail = reply.incomplete() ? "回复未完" : reply.high() ? "高思考" : null;
        Runnable archive = tagId > 0 && saved ? null : () -> startActivity(StoryJournalActivity.draftIntent(this,
                StoryChatStore.replyTitle(this, session, number), reply.answer()));
        bubble(group, false, reply.model(), reply.answer(), detail, true, archive);
    }

    private TextView bubble(LinearLayout group, boolean outgoing, String name, String body, String info,
                            boolean formatted, Runnable archive) {
        LinearLayout message = column();
        message.setPadding(dp(14), dp(11), dp(14), dp(11));
        message.setBackground(Ui.box(this, outgoing ? colors.accent() : colors.panel(), 17,
                outgoing ? 0 : colors.border()));
        TextView who = Ui.label(this, name, 13, colors.accentInk(), true);
        who.setMaxLines(1);
        who.setEllipsize(TextUtils.TruncateAt.END);
        message.addView(who);
        TextView words = null;
        if (formatted) {
            for (StoryDiagramMarkup.Block block : StoryDiagramMarkup.blocks(body)) {
                if (block.diagram()) addDiagram(message, block.text());
                else addBody(message, block.text().trim());
            }
        } else {
            words = addBody(message, body);
        }
        if (info != null) put(message, label(info, 13), 6);
        if (archive != null) {
            LinearLayout.LayoutParams button = new LinearLayout.LayoutParams(-2, -2);
            button.topMargin = dp(9);
            message.addView(Ui.action(this, "存入剧情标签", false, archive), button);
        }
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(12);
        layout.setMarginStart(outgoing ? dp(42) : 0);
        layout.setMarginEnd(outgoing ? 0 : dp(24));
        group.addView(message, layout);
        return words;
    }

    private TextView addBody(LinearLayout message, String body) {
        TextView words = Ui.label(this, body, 16, colors.ink(), false);
        words.setTextIsSelectable(true);
        words.setLineSpacing(dp(4), 1);
        put(message, words, 6);
        return words;
    }

    private void addDiagram(LinearLayout message, String source) {
        LinearLayout.LayoutParams display = new LinearLayout.LayoutParams(-1, dp(268));
        display.topMargin = dp(10);
        message.addView(new StoryDiagramView(this, source, false), display);
        LinearLayout.LayoutParams action = new LinearLayout.LayoutParams(-2, -2);
        action.topMargin = dp(6);
        message.addView(Ui.action(this, "放大流程图", false,
                () -> startActivity(StoryDiagramActivity.preview(this, source))), action);
    }

    private void updateControls() {
        boolean idle = pending == null;
        effort.setText(high ? "高思考" : "模型默认");
        effort.setEnabled(idle);
        conversationMenu.setEnabled(idle);
        attachment.setText(chat == null ? getString(R.string.chat_choose_image_label, images.label()) : images.label());
        attachment.setEnabled(idle && chat == null && !session.isEmpty());
        composer.setEnabled(idle);
        action.setEnabled(idle || !pending.control().stopped());
        action.setText(idle ? "发送" : "停止");
    }

    private void showLatest() {
        scroll.post(() -> scroll.scrollTo(0, Math.max(0, feed.getHeight() - scroll.getHeight())));
    }

    private void setStatus(String text) {
        status.setText(text);
        status.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private int dp(int value) { return Ui.dp(this, value); }

    private LinearLayout column() {
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        return layout;
    }

    private LinearLayout row() {
        LinearLayout layout = new LinearLayout(this);
        layout.setGravity(Gravity.CENTER_VERTICAL);
        return layout;
    }

    private void put(LinearLayout parent, View item, int margin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = dp(margin);
        parent.addView(item, layout);
    }
}
