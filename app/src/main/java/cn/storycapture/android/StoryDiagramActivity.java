package cn.storycapture.android;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.widget.LinearLayout;

public final class StoryDiagramActivity extends Activity {
    private LinearLayout screen;
    private StoryDiagramView diagram;

    static Intent preview(Context context, String source) {
        return new Intent(context, StoryDiagramActivity.class).putExtra("diagram", source);
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        String source = getIntent().getStringExtra("diagram");
        if (source == null) { finish(); return; }
        screen = new LinearLayout(this);
        screen.setOrientation(LinearLayout.VERTICAL);
        Ui.Colors colors = Ui.colors(this);
        screen.setBackgroundColor(colors.panel());
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            screen.setOnApplyWindowInsetsListener((view, insets) -> {
                var safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
                return insets;
            });
        }
        LinearLayout tools = new LinearLayout(this);
        tools.setPadding(Ui.dp(this, 14), Ui.dp(this, 6), Ui.dp(this, 14), Ui.dp(this, 6));
        tools.setGravity(android.view.Gravity.CENTER_VERTICAL);
        tools.addView(Ui.action(this, "返回对话", false, this::finish));
        var title = Ui.label(this, "剧情流程图", 21, colors.ink(), true);
        title.setPadding(Ui.dp(this, 12), 0, 0, 0);
        tools.addView(title, new LinearLayout.LayoutParams(0, -2, 1));
        screen.addView(tools);
        diagram = new StoryDiagramView(this, source, true);
        screen.addView(diagram, new LinearLayout.LayoutParams(-1, 0, 1));
        setContentView(screen);
    }

    @Override protected void onDestroy() {
        if (diagram != null) {
            screen.removeView(diagram);
            diagram.destroy();
        }
        super.onDestroy();
    }
}
