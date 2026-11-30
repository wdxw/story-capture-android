package cn.storycapture.android;

import android.app.Activity;
import android.os.Build;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

abstract class StoryAiActivity extends Activity {
    protected Ui.Colors colors;
    protected LinearLayout form;

    protected void buildForm(String title) {
        colors = Ui.colors(this);
        ScrollView scroll = new ScrollView(this);
        scroll.setId(R.id.ai_scroll);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(colors.background());
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            scroll.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        form = new LinearLayout(this);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setFocusableInTouchMode(true);
        int padding = Ui.dp(this, 22);
        form.setPadding(padding, padding, padding, padding);
        scroll.addView(form);
        setContentView(scroll);
        form.addView(Ui.action(this, "返回", false, this::onBackPressed), new LinearLayout.LayoutParams(-2, -2));
        add(Ui.label(this, title, 30, colors.ink(), true), 14);
    }

    protected void add(View child, int margin) {
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(-1, -2);
        layout.topMargin = Ui.dp(this, margin);
        form.addView(child, layout);
    }

    protected TextView label(String text, int size) {
        return Ui.label(this, text, size, colors.muted(), false);
    }

    protected EditText field(int id, String hint, String initial, int inputType, boolean multiline) {
        EditText input = new EditText(this);
        input.setId(id);
        input.setHint(hint);
        input.setInputType(inputType);
        input.setSingleLine(!multiline);
        input.setTextSize(16);
        input.setTextColor(colors.ink());
        input.setHintTextColor(colors.muted());
        input.setBackground(Ui.box(this, colors.panel(), 12, colors.border()));
        int padding = Ui.dp(this, 12);
        input.setPadding(padding, padding, padding, padding);
        input.setText(initial);
        return input;
    }

    protected void dismissKeyboard() {
        View focus = getCurrentFocus();
        if (focus != null) getSystemService(InputMethodManager.class).hideSoftInputFromWindow(focus.getWindowToken(), 0);
    }

    protected static String value(EditText field) { return field.getText().toString(); }
}
