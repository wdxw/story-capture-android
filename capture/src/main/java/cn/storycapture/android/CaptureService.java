package cn.storycapture.android;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import cn.storycapture.capture.R;

public final class CaptureService extends Service implements ProjectionCapture.Events {
    static final String ACTION_START = "cn.storycapture.android.START";
    static final String ACTION_STOP = "cn.storycapture.android.STOP";
    private static final String ACTION_MANUAL_MODE = "cn.storycapture.android.MANUAL_MODE";
    static final String EXTRA_RESULT = "permissionResult";
    static final String EXTRA_DATA = "permissionData";
    static final String EXTRA_SESSION = "session";
    static final String EXTRA_SHOW_RESULTS = "showResults";
    static final String EXTRA_RETURN_TO = "returnTo";

    private static final String CHANNEL = "screen-capture";
    private static final int NOTIFICATION = 1;
    private static final int OVERLAY_SETTLE_MS = 80;
    private static final int BUTTON_HEIGHT = 48;
    private static final int MODE_WIDTH = 64;
    private static final int SCREENSHOT_WIDTH = 64;
    private static final int STOP_WIDTH = 104;
    private static final int SELECT_WIDTH = 112;
    private static final int BUTTON_GAP = 6;
    private static String runningSession;

    private enum State { STARTING, READY, SELECTING, CAPTURING, STOPPING }

    private record ControlPosition(Rect bounds, boolean vertical) { }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable resize = this::onResize;
    private final DisplayManager.DisplayListener displayChanges = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int id) { }
        @Override public void onDisplayRemoved(int id) { }
        @Override public void onDisplayChanged(int id) {
            if (id == Display.DEFAULT_DISPLAY) scheduleResize();
        }
    };
    private WindowManager windows;
    private Context overlayContext;
    private ProjectionCapture capture;
    private ScreenSize screen;
    private State state = State.STARTING;
    private LinearLayout bubble;
    private TextView modeButton;
    private TextView screenshotButton;
    private TextView stopButton;
    private SelectionOverlay selector;
    private Rect activeRegion;
    private boolean automatic = true;
    private boolean frameReady;
    private boolean controlsOverlap;
    private String session;
    private Intent returnTo;
    private int count;
    private boolean showResults;
    private boolean destroyed;

    static boolean isRunning() {
        return runningSession != null;
    }

    static boolean isRunning(String id) {
        return id.equals(runningSession);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        DisplayManager displays = getSystemService(DisplayManager.class);
        overlayContext = this;
        if (Build.VERSION.SDK_INT >= 30) {
            Display display = displays.getDisplay(Display.DEFAULT_DISPLAY);
            overlayContext = createDisplayContext(display)
                    .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
        }
        windows = overlayContext.getSystemService(WindowManager.class);
        displays.registerDisplayListener(displayChanges, main);
    }

    @Override
    @SuppressWarnings("deprecation")
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(intent.getAction())) {
            if (capture == null) stopSelf();
            else requestStop(intent.getBooleanExtra(EXTRA_SHOW_RESULTS, false));
            return START_NOT_STICKY;
        }
        if (ACTION_MANUAL_MODE.equals(intent.getAction())) {
            if (state == State.CAPTURING && automatic && controlsOverlap) toggleMode();
            return START_NOT_STICKY;
        }
        if (capture != null) return START_NOT_STICKY;
        Intent data = intent.getParcelableExtra(EXTRA_DATA);
        int result = intent.getIntExtra(EXTRA_RESULT, Activity.RESULT_CANCELED);
        if (!ACTION_START.equals(intent.getAction()) || data == null || result != Activity.RESULT_OK) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            SessionStore store = new SessionStore(this);
            String requested = intent.getStringExtra(EXTRA_SESSION);
            session = store.session(requested) == null ? store.newId() : requested;
            returnTo = resultTarget(intent.getParcelableExtra(EXTRA_RETURN_TO));
            count = store.images(session).size();
            NotificationManager notifications = getSystemService(NotificationManager.class);
            notifications.createNotificationChannel(new NotificationChannel(CHANNEL, "屏幕录制",
                    NotificationManager.IMPORTANCE_LOW));
            Notification notification = buildNotification("切回游戏后，点击悬浮按钮框选对白");
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
            } else {
                startForeground(NOTIFICATION, notification);
            }
            screen = ScreenSize.read(overlayContext);
            runningSession = session;
            capture = new ProjectionCapture(this, store, session, count, this);
            capture.open(result, data, screen);
        } catch (RuntimeException error) {
            Log.e("StoryCapture", "Could not start capture service", error);
            Toast.makeText(this, "无法启动录制，请重新授权。", Toast.LENGTH_LONG).show();
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification buildNotification(String status) {
        int flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent home = PendingIntent.getActivity(this, 0, resultsIntent(), flags);
        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent stopAction = PendingIntent.getService(this, 1, stop, flags);
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_capture)
                .setContentTitle(getApplicationInfo().loadLabel(getPackageManager()))
                .setContentText(status)
                .setContentIntent(home)
                .addAction(new Notification.Action.Builder(null, "停止录制", stopAction).build())
                .setOnlyAlertOnce(true)
                .setOngoing(true);
        if (state == State.CAPTURING && frameReady && controlsOverlap && automatic) {
            Intent manual = new Intent(this, CaptureService.class).setAction(ACTION_MANUAL_MODE);
            PendingIntent manualAction = PendingIntent.getService(this, 2, manual, flags);
            builder.addAction(new Notification.Action.Builder(null, "切换为手动", manualAction).build());
        }
        return builder.build();
    }

    @Override
    public void onReady() {
        if (destroyed || state != State.STARTING) return;
        state = State.READY;
        showBubble();
    }

    private void showBubble() {
        boolean recording = state == State.CAPTURING;
        ControlPosition position = controlPosition(recording ? activeRegion : null, recording);
        controlsOverlap = recording && position == null;
        if (controlsOverlap && automatic) return;
        if (controlsOverlap) position = controlPosition(null, true);
        if (position == null) {
            requestStop(false);
            return;
        }
        bubble = new LinearLayout(overlayContext);
        bubble.setOrientation(position.vertical() ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        bubble.setElevation(Ui.dp(this, 4));
        modeButton = addButton(modeLabel(), false, MODE_WIDTH, this::toggleMode);
        if (recording) {
            screenshotButton = addButton("截图", true, SCREENSHOT_WIDTH, this::takeScreenshot);
            screenshotButton.setContentDescription("手动截图");
            stopButton = addButton(stopLabel(), false, STOP_WIDTH, () -> requestStop(true));
        } else {
            addButton("框选对白", true, SELECT_WIDTH, this::selectRegion);
        }
        updateCaptureButtons();
        Rect location = position.bounds();
        WindowManager.LayoutParams params = overlayParams(location.width(), location.height());
        params.x = location.left;
        params.y = location.top;
        try {
            windows.addView(bubble, params);
        } catch (RuntimeException error) {
            Log.e("StoryCapture", "Could not attach bubble", error);
            Toast.makeText(this, "无法显示悬浮窗，请检查悬浮窗权限。", Toast.LENGTH_LONG).show();
            requestStop(false);
        }
    }

    private TextView addButton(String label, boolean primary, int width, Runnable click) {
        TextView button = Ui.action(overlayContext, label, primary, click);
        button.setSingleLine(true);
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                Ui.dp(overlayContext, width), Ui.dp(overlayContext, BUTTON_HEIGHT));
        if (bubble.getChildCount() > 0) {
            int gap = Ui.dp(overlayContext, BUTTON_GAP);
            if (bubble.getOrientation() == LinearLayout.VERTICAL) params.topMargin = gap;
            else params.setMarginStart(gap);
        }
        bubble.addView(button, params);
        return button;
    }

    @SuppressLint("RtlHardcoded") // Screen capture uses physical coordinates.
    private WindowManager.LayoutParams overlayParams(int width, int height) {
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(width, height,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.TOP | Gravity.LEFT;
        if (Build.VERSION.SDK_INT >= 30) {
            params.setFitInsetsTypes(0);
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } else if (Build.VERSION.SDK_INT >= 28) {
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }
        return params;
    }

    private ControlPosition controlPosition(Rect area, boolean recording) {
        int gap = Ui.dp(overlayContext, BUTTON_GAP);
        int mode = Ui.dp(overlayContext, MODE_WIDTH);
        int last = Ui.dp(overlayContext, recording ? STOP_WIDTH : SELECT_WIDTH);
        int screenshot = recording ? Ui.dp(overlayContext, SCREENSHOT_WIDTH) + gap : 0;
        int height = Ui.dp(overlayContext, BUTTON_HEIGHT);
        Rect horizontal = bubbleLocation(area, mode + gap + screenshot + last, height);
        if (horizontal != null) return new ControlPosition(horizontal, false);
        Rect vertical = bubbleLocation(area, last, height * (recording ? 3 : 2) + gap * (recording ? 2 : 1));
        return vertical == null ? null : new ControlPosition(vertical, true);
    }

    private Rect bubbleLocation(Rect area, int width, int height) {
        int margin = Ui.dp(overlayContext, 12);
        Rect keepClear = area == null ? new Rect() : new Rect(area);
        if (area != null) keepClear.inset(-Ui.dp(overlayContext, 8), -Ui.dp(overlayContext, 8));
        int left = margin;
        int right = screen.width() - width - margin;
        int top = Ui.dp(this, 52);
        int bottom = screen.height() - height - Ui.dp(this, 44);
        if (right < left || bottom < top) return null;
        for (int y : new int[]{top, bottom}) {
            for (int x : new int[]{right, left}) {
                Rect place = new Rect(x, y, x + width, y + height);
                if (!Rect.intersects(place, keepClear)) return place;
            }
        }
        return null;
    }

    private void selectRegion() {
        hideBubble();
        state = State.SELECTING;
        selector = new SelectionOverlay(overlayContext, this::cancelSelection, this::acceptRegion,
                area -> controlPosition(area, true) != null,
                automatic ? "大范围自动截图可从录制通知切换为手动" : "大范围截图时会短暂隐藏悬浮按钮");
        try {
            windows.addView(selector, overlayParams(
                    WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT));
        } catch (RuntimeException error) {
            Log.e("StoryCapture", "Could not attach selector", error);
            Toast.makeText(this, "无法显示框选界面。", Toast.LENGTH_LONG).show();
            requestStop(false);
        }
    }

    private void cancelSelection() {
        hideSelector();
        state = State.READY;
        showBubble();
    }

    private void acceptRegion(Rect area) {
        if (state != State.SELECTING) return;
        if (!area.intersect(0, 0, screen.width(), screen.height()) || area.width() < 8 || area.height() < 8) {
            selector.showError("区域太小，请重新框选");
            return;
        }
        hideSelector();
        state = State.CAPTURING;
        activeRegion = area;
        frameReady = false;
        showBubble();
        main.postDelayed(() -> {
            if (activeRegion != area) return;
            capture.begin(area, automatic, () -> {
                if (activeRegion != area) return;
                frameReady = true;
                updateCaptureButtons();
                refreshNotification();
            });
        }, OVERLAY_SETTLE_MS);
        refreshNotification();
    }

    private void toggleMode() {
        if (state != State.READY && (state != State.CAPTURING || !frameReady)) return;
        automatic = !automatic;
        if (state == State.CAPTURING) {
            if (automatic && controlsOverlap) {
                hideBubble();
                Rect area = activeRegion;
                long hiddenAt = SystemClock.uptimeMillis() + 1;
                main.postDelayed(() -> {
                    if (activeRegion == area && automatic) capture.setAutomatic(true, hiddenAt);
                }, OVERLAY_SETTLE_MS);
            } else {
                capture.setAutomatic(automatic, 0);
                if (controlsOverlap && bubble == null) showBubble();
            }
            refreshNotification();
        }
        updateCaptureButtons();
    }

    private void takeScreenshot() {
        if (state != State.CAPTURING || !frameReady) return;
        if (!controlsOverlap) {
            capture.takeScreenshot(0, this::onManualScreenshot);
            return;
        }
        LinearLayout controls = bubble;
        if (controls.getVisibility() != View.VISIBLE) return;
        controls.setVisibility(View.INVISIBLE);
        long hiddenAt = SystemClock.uptimeMillis() + 1;
        main.postDelayed(() -> {
            if (bubble != controls || state != State.CAPTURING) return;
            capture.takeScreenshot(hiddenAt, saved -> {
                if (bubble != controls || state != State.CAPTURING) return;
                controls.setVisibility(View.VISIBLE);
                onManualScreenshot(saved);
            });
        }, OVERLAY_SETTLE_MS);
    }

    private void onManualScreenshot(boolean captured) {
        if (!captured && state == State.CAPTURING && !destroyed) {
            Toast.makeText(this, "画面尚未刷新，请再点一次截图。", Toast.LENGTH_SHORT).show();
        }
    }

    private String modeLabel() {
        return automatic ? "自动" : "手动";
    }

    private void updateCaptureButtons() {
        if (modeButton != null) {
            modeButton.setText(modeLabel());
            modeButton.setContentDescription(automatic ? "当前为自动模式，点按切换为手动"
                    : "当前为手动模式，点按切换为自动");
            modeButton.setEnabled(state == State.READY || frameReady);
        }
        if (screenshotButton != null) screenshotButton.setEnabled(frameReady);
    }

    @Override
    public void onConfigurationChanged(Configuration configuration) {
        super.onConfigurationChanged(configuration);
        scheduleResize();
    }

    private void scheduleResize() {
        main.removeCallbacks(resize);
        main.postDelayed(resize, 150);
    }

    @Override
    public void onResize() {
        if (destroyed || capture == null || state == State.STOPPING) return;
        ScreenSize next = ScreenSize.read(overlayContext);
        if (next.equals(screen)) return;
        screen = next;
        capture.resize(next);
        if (state == State.STARTING) return;
        activeRegion = null;
        hideSelector();
        hideBubble();
        state = State.READY;
        showBubble();
        Toast.makeText(this, "屏幕尺寸已变化，请重新框选对白。", Toast.LENGTH_SHORT).show();
        refreshNotification();
    }

    @Override
    public void onSaved(int number) {
        if (destroyed) return;
        count = number;
        if (stopButton != null && state == State.CAPTURING) stopButton.setText(stopLabel());
        if (state != State.STOPPING) refreshNotification();
    }

    private String stopLabel() {
        return "停止 · " + count;
    }

    private void refreshNotification() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) return;
        String status = state == State.CAPTURING ? modeLabel() + "模式 · 已保存 " + count + " 张对白截图"
                : "点击悬浮按钮框选对白";
        getSystemService(NotificationManager.class).notify(NOTIFICATION, buildNotification(status));
    }

    private void requestStop(boolean openResults) {
        if (state == State.STOPPING) return;
        state = State.STOPPING;
        activeRegion = null;
        showResults = openResults;
        if (!openResults) hideBubble();
        else if (stopButton != null) {
            stopButton.setText("正在停止…");
            stopButton.setEnabled(false);
            modeButton.setEnabled(false);
            screenshotButton.setEnabled(false);
        }
        hideSelector();
        capture.stop(true);
    }

    @Override
    public void onStopped(String error) {
        if (destroyed) return;
        state = State.STOPPING;
        activeRegion = null;
        runningSession = null;
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show();
        if (showResults) {
            try {
                startActivity(resultsIntent());
            } catch (RuntimeException launchError) {
                Log.w("StoryCapture", "Could not open results", launchError);
                Toast.makeText(this, "录制已结束，打开应用查看截图。", Toast.LENGTH_SHORT).show();
            }
        }
        hideSelector();
        hideBubble();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private Intent resultTarget(Intent target) {
        ComponentName name = target == null ? null : target.getComponent();
        if (name != null && getPackageName().equals(name.getPackageName())) return target;
        Intent launcher = getPackageManager().getLaunchIntentForPackage(getPackageName());
        if (launcher == null) throw new IllegalStateException("Missing capture results activity");
        return launcher;
    }

    private Intent resultsIntent() {
        return new Intent(returnTo)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP)
                .putExtra(EXTRA_SESSION, session);
    }

    private void hideBubble() {
        removeOverlay(bubble);
        bubble = null;
        modeButton = null;
        screenshotButton = null;
        stopButton = null;
    }

    private void hideSelector() {
        removeOverlay(selector);
        selector = null;
    }

    private void removeOverlay(View view) {
        if (view != null && view.getParent() != null) windows.removeViewImmediate(view);
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        activeRegion = null;
        runningSession = null;
        main.removeCallbacksAndMessages(null);
        getSystemService(DisplayManager.class).unregisterDisplayListener(displayChanges);
        hideSelector();
        hideBubble();
        if (capture != null) capture.stop(false);
        super.onDestroy();
    }
}
