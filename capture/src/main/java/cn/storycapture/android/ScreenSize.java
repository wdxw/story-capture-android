package cn.storycapture.android;

import android.content.Context;
import android.graphics.Rect;
import android.os.Build;
import android.util.DisplayMetrics;
import android.view.WindowManager;

record ScreenSize(int width, int height, int densityDpi) {
    @SuppressWarnings("deprecation")
    static ScreenSize read(Context context) {
        WindowManager windows = context.getSystemService(WindowManager.class);
        if (Build.VERSION.SDK_INT >= 30) {
            Rect bounds = windows.getMaximumWindowMetrics().getBounds();
            return new ScreenSize(bounds.width(), bounds.height(),
                    context.getResources().getConfiguration().densityDpi);
        }
        DisplayMetrics metrics = new DisplayMetrics();
        windows.getDefaultDisplay().getRealMetrics(metrics);
        return new ScreenSize(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi);
    }
}
