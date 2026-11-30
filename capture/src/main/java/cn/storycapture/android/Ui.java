package cn.storycapture.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.widget.Button;
import android.widget.TextView;

import cn.storycapture.capture.R;

final class Ui {
    record Colors(int background, int panel, int border, int ink, int muted, int accent, int accentInk) {}

    static Colors colors(Context context) {
        return new Colors(context.getColor(R.color.capture_background), context.getColor(R.color.capture_panel),
                context.getColor(R.color.capture_border), context.getColor(R.color.capture_ink),
                context.getColor(R.color.capture_muted), context.getColor(R.color.capture_accent),
                context.getColor(R.color.capture_accent_ink));
    }

    static int dp(Context context, int amount) {
        return Math.round(amount * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable box(Context context, int fill, int radius, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(context, radius));
        if (stroke != 0) shape.setStroke(dp(context, 1), stroke);
        return shape;
    }

    static TextView label(Context context, String text, int size, int color, boolean bold) {
        TextView view = new TextView(context);
        view.setText(text);
        view.setTextSize(size);
        view.setTextColor(color);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    static TextView action(Context context, String text, boolean primary, Runnable onClick) {
        Colors colors = colors(context);
        Button view = new Button(context);
        view.setText(text);
        view.setTextSize(15);
        view.setTextColor(primary ? colors.accentInk() : colors.ink());
        view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        view.setAllCaps(false);
        view.setGravity(Gravity.CENTER);
        view.setMinHeight(dp(context, 48));
        view.setPadding(dp(context, 12), 0, dp(context, 12), 0);
        int ripple = (colors.ink() & 0x00ffffff) | 0x22000000;
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(ripple),
                box(context, primary ? colors.accent() : colors.panel(), 14, primary ? 0 : colors.border()), null));
        view.setOnClickListener(clicked -> onClick.run());
        return view;
    }
}
