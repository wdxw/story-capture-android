package cn.storycapture.android;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.Region;
import android.os.Build;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Consumer;
import java.util.function.Predicate;

@SuppressLint("ViewConstructor") // Created in code with the service's selection callbacks.
final class SelectionOverlay extends FrameLayout {
    private static final String SELECT_PROMPT = "拖动屏幕，框住对白区域";
    private final Rect area = new Rect();
    private final Paint outline = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextView instruction;
    private final TextView confirm;
    private final LinearLayout toolbar;
    private final int margin;
    private final Predicate<Rect> allowsControls;
    private final String wideRegionPrompt;
    private float firstX;
    private float firstY;

    SelectionOverlay(Context context, Runnable cancel, Consumer<Rect> submit,
                     Predicate<Rect> allowsControls, String wideRegionPrompt) {
        super(context);
        this.allowsControls = allowsControls;
        this.wideRegionPrompt = wideRegionPrompt;
        setWillNotDraw(false);
        margin = Ui.dp(context, 16);
        Ui.Colors colors = Ui.colors(context);
        outline.setColor(colors.accent());
        outline.setStyle(Paint.Style.STROKE);
        outline.setStrokeWidth(Ui.dp(context, 2));

        instruction = Ui.label(context, SELECT_PROMPT, 16, colors.ink(), true);
        instruction.setGravity(Gravity.CENTER);
        instruction.setPadding(margin, Ui.dp(context, 10), margin, Ui.dp(context, 10));
        instruction.setBackground(Ui.box(context, colors.background(), 12, colors.border()));
        addView(instruction, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL));

        toolbar = new LinearLayout(context);
        toolbar.setOrientation(LinearLayout.HORIZONTAL);
        addView(toolbar, new LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));
        TextView cancelButton = Ui.action(context, "返回", false, cancel);
        toolbar.addView(cancelButton, new LinearLayout.LayoutParams(Ui.dp(context, 84), Ui.dp(context, 48)));
        confirm = Ui.action(context, "开始截图", true, () -> submit.accept(onScreen()));
        LinearLayout.LayoutParams confirmParams =
                new LinearLayout.LayoutParams(Ui.dp(context, 124), Ui.dp(context, 48));
        confirmParams.leftMargin = margin;
        toolbar.addView(confirm, confirmParams);
        validate();
        updateInsets(margin + Ui.dp(context, 36), margin + Ui.dp(context, 20));
        setOnApplyWindowInsetsListener((view, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                var safe = insets.getInsetsIgnoringVisibility(
                        WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                updateInsets(safe.top + margin, safe.bottom + margin);
            }
            return insets;
        });
    }

    private void updateInsets(int top, int bottom) {
        LayoutParams title = (LayoutParams) instruction.getLayoutParams();
        title.topMargin = top;
        instruction.setLayoutParams(title);
        LayoutParams controls = (LayoutParams) toolbar.getLayoutParams();
        controls.bottomMargin = bottom;
        toolbar.setLayoutParams(controls);
    }

    private Rect onScreen() {
        int[] location = new int[2];
        getLocationOnScreen(location);
        Rect result = new Rect(area);
        result.offset(location[0], location[1]);
        return result;
    }

    void showError(String message) {
        instruction.setText(message);
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onDraw(Canvas canvas) {
        canvas.save();
        canvas.clipRect(0, 0, getWidth(), getHeight());
        if (!area.isEmpty()) canvas.clipRect(area, Region.Op.DIFFERENCE);
        canvas.drawColor(Color.argb(160, 0, 0, 0));
        canvas.restore();
        if (!area.isEmpty()) canvas.drawRect(area, outline);
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        float x = Math.max(0, Math.min(getWidth(), event.getX()));
        float y = Math.max(0, Math.min(getHeight(), event.getY()));
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN -> {
                firstX = x;
                firstY = y;
                area.setEmpty();
            }
            case MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                area.set((int) Math.floor(Math.min(firstX, x)), (int) Math.floor(Math.min(firstY, y)),
                        (int) Math.ceil(Math.max(firstX, x)), (int) Math.ceil(Math.max(firstY, y)));
                if (event.getActionMasked() == MotionEvent.ACTION_UP) performClick();
            }
            case MotionEvent.ACTION_CANCEL -> area.setEmpty();
            default -> { return true; }
        }
        validate();
        invalidate();
        return true;
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    private void validate() {
        boolean largeEnough = area.width() >= Ui.dp(getContext(), 48)
                && area.height() >= Ui.dp(getContext(), 24);
        confirm.setEnabled(largeEnough);
        confirm.setAlpha(largeEnough ? 1f : 0.45f);
        instruction.setText(largeEnough && !allowsControls.test(onScreen())
                ? wideRegionPrompt : SELECT_PROMPT);
    }
}
