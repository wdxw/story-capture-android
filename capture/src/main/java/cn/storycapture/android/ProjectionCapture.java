package cn.storycapture.android;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

final class ProjectionCapture {
    interface Events {
        void onReady();
        void onResize();
        void onSaved(int number);
        void onStopped(String error);
    }

    private static final String TAG = "StoryCapture";
    private static final long SAMPLE_INTERVAL_MS = 40;
    private static final int MAX_PENDING_WRITES = 4;
    private final Context context;
    private final SessionStore store;
    private final String id;
    private final Events events;
    private final HandlerThread thread = new HandlerThread("story-capture-frames");
    private final HandlerThread writerThread = new HandlerThread("story-capture-png");
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler worker;
    private final Handler writer;
    private final Semaphore writeSlots = new Semaphore(MAX_PENDING_WRITES);
    private final Runnable save = this::saveStableCandidate;
    private final Runnable sample = this::sampleLatest;
    private final MediaProjection.Callback callback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            sampleLatest();
            queueCandidate();
            finish(null);
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            if (size != null && (size.width() != width || size.height() != height)) {
                main.post(events::onResize);
            }
        }
    };
    private MediaProjection projection;
    private VirtualDisplay display;
    private ImageReader reader;
    private ScreenSize size;
    private Rect region;
    private DialogueDetector detector;
    private Bitmap candidate;
    private int sampleWidth;
    private int sampleHeight;
    private int[] levels;
    private int[] colors;
    private Image latestImage;
    private long latestAt;
    private long nextSample;
    private boolean samplePending;
    private boolean automatic;
    private Runnable firstFrame;
    private int count;
    private boolean closed;
    private String writeError; // Accessed on the writer thread.

    ProjectionCapture(Context context, SessionStore store, String id, int initialCount, Events events) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.id = id;
        this.events = events;
        count = initialCount;
        thread.start();
        worker = new Handler(thread.getLooper());
        writerThread.start();
        writer = new Handler(writerThread.getLooper());
    }

    void open(int result, Intent data, ScreenSize initialSize) {
        worker.post(() -> {
            try {
                size = initialSize;
                MediaProjectionManager manager = context.getSystemService(MediaProjectionManager.class);
                projection = manager.getMediaProjection(result, data);
                if (projection == null) throw new IllegalStateException("Missing MediaProjection");
                projection.registerCallback(callback, worker);
                display = projection.createVirtualDisplay("StoryCapture",
                        size.width(), size.height(), size.densityDpi(),
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, null, null, worker);
                if (display == null) throw new IllegalStateException("Missing virtual display");
                main.post(events::onReady);
            } catch (RuntimeException error) {
                fail("无法开始屏幕录制，请重新授权。", error);
            }
        });
    }

    void resize(ScreenSize newSize) {
        worker.post(() -> {
            if (closed || newSize.equals(size)) return;
            try {
                queueCandidate();
                detach();
                size = newSize;
                display.resize(size.width(), size.height(), size.densityDpi());
            } catch (RuntimeException error) {
                fail("无法调整录制尺寸，请重新授权。", error);
            }
        });
    }

    void begin(Rect area, boolean automaticMode, Runnable onFirstFrame) {
        worker.post(() -> {
            if (closed) return;
            try {
                region = new Rect(area);
                detector = new DialogueDetector();
                sampleWidth = Math.min(region.width(), 768);
                sampleHeight = Math.min(region.height(), 360);
                levels = new int[sampleWidth * sampleHeight];
                colors = new int[region.width() * region.height()];
                automatic = automaticMode;
                firstFrame = onFirstFrame;
                nextSample = 0;
                reader = ImageReader.newInstance(size.width(), size.height(), PixelFormat.RGBA_8888, 3);
                reader.setOnImageAvailableListener(this::onImage, worker);
                display.setSurface(reader.getSurface());
            } catch (RuntimeException error) {
                fail("无法读取屏幕画面，请重新授权。", error);
            }
        });
    }

    void setAutomatic(boolean enabled, long earliestFrameTime) {
        worker.post(() -> {
            if (reader == null || closed || automatic == enabled) return;
            automatic = enabled;
            samplePending = false;
            worker.removeCallbacks(save);
            worker.removeCallbacks(sample);
            detector.discard();
            recycleCandidate();
            if (!automatic) return;

            onImage(reader);
            if (latestImage != null && latestAt >= earliestFrameTime) {
                samplePending = true;
                sampleLatest();
            }
        });
    }

    void takeScreenshot(long earliestFrameTime, Consumer<Boolean> complete) {
        worker.post(() -> {
            boolean captured = false;
            try {
                if (reader == null || closed) return;
                onImage(reader);
                if (latestImage == null || latestAt < earliestFrameTime) return;
                if (automatic && latestAt >= detector.readyAt()) queueCandidate();

                Image.Plane plane = latestImage.getPlanes()[0];
                ByteBuffer pixels = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                byte[] strokes = readStrokes(pixels, rowStride, pixelStride);
                updateCandidate(pixels, rowStride, pixelStride);
                detector.commit(strokes);
                samplePending = false;
                worker.removeCallbacks(sample);
                queueFrame();
                captured = true;
            } catch (RuntimeException error) {
                fail("读取画面失败，本次录制已停止。", error);
            } finally {
                boolean result = captured;
                main.post(() -> complete.accept(result));
            }
        });
    }

    void stop(boolean saveLast) {
        worker.post(() -> {
            if (saveLast && automatic && !closed && reader != null) {
                onImage(reader);
                sampleLatest();
                queueCandidate();
            }
            finish(null);
        });
    }

    private void onImage(ImageReader source) {
        if (source != reader || closed) return;
        try {
            long deadline = detector.readyAt();
            if (samplePending && latestAt < deadline && SystemClock.uptimeMillis() >= deadline) {
                // Do not overwrite a frame that could invalidate the current deadline.
                sampleLatest();
                if (closed) return;
            }
            Image latest = source.acquireLatestImage();
            if (latest == null) return;
            if (latestImage != null) latestImage.close();
            latestImage = latest;
            latestAt = SystemClock.uptimeMillis();
            if (automatic && !samplePending) {
                samplePending = true;
                worker.postAtTime(sample, nextSample);
            }
            if (firstFrame != null) {
                main.post(firstFrame);
                firstFrame = null;
            }
        } catch (RuntimeException error) {
            fail("读取画面失败，本次录制已停止。", error);
        }
    }

    private void sampleLatest() {
        if (!samplePending) return;
        samplePending = false;
        try {
            worker.removeCallbacks(sample);
            nextSample = SystemClock.uptimeMillis() + SAMPLE_INTERVAL_MS;
            // A page that already settled belongs before the newly arrived frame.
            if (latestAt >= detector.readyAt()) queueCandidate();
            Image.Plane plane = latestImage.getPlanes()[0];
            ByteBuffer pixels = plane.getBuffer().order(ByteOrder.LITTLE_ENDIAN);
            int rowStride = plane.getRowStride();
            int pixelStride = plane.getPixelStride();
            byte[] strokes = readStrokes(pixels, rowStride, pixelStride);
            switch (detector.observe(strokes, latestAt)) {
                case REPLACE -> updateCandidate(pixels, rowStride, pixelStride);
                case DISCARD -> recycleCandidate();
                case KEEP -> { }
            }
            worker.removeCallbacks(save);
            if (candidate != null) worker.postAtTime(save, detector.readyAt());
        } catch (RuntimeException error) {
            fail("读取画面失败，本次录制已停止。", error);
        }
    }

    private void saveStableCandidate() {
        // Check for a frame that arrived during the settle window before committing.
        sampleLatest();
        if (candidate != null && SystemClock.uptimeMillis() >= detector.readyAt()) queueCandidate();
    }

    private byte[] readStrokes(ByteBuffer pixels, int rowStride, int pixelStride) {
        for (int y = 0; y < sampleHeight; y++) {
            int row = (region.top + (2 * y + 1) * region.height() / (2 * sampleHeight)) * rowStride;
            for (int x = 0; x < sampleWidth; x++) {
                int column = region.left + (2 * x + 1) * region.width() / (2 * sampleWidth);
                int rgba = pixels.getInt(row + column * pixelStride);
                levels[y * sampleWidth + x] = (77 * (rgba & 255) + 150 * ((rgba >>> 8) & 255)
                        + 29 * ((rgba >>> 16) & 255)) >>> 8;
            }
        }
        return DialogueDetector.strokes(levels, sampleWidth, sampleHeight);
    }

    private void updateCandidate(ByteBuffer pixels, int rowStride, int pixelStride) {
        int width = region.width();
        int height = region.height();
        for (int y = 0; y < height; y++) {
            int source = (region.top + y) * rowStride + region.left * pixelStride;
            for (int x = 0; x < width; x++) {
                int rgba = pixels.getInt(source + x * pixelStride);
                colors[y * width + x] = 0xff000000 | (rgba & 0x0000ff00)
                        | ((rgba & 255) << 16) | ((rgba >>> 16) & 255);
            }
        }
        if (candidate == null) candidate = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        candidate.setPixels(colors, 0, width, 0, 0, width, height);
    }

    private void queueCandidate() {
        if (closed || candidate == null) return;
        detector.commit();
        queueFrame();
    }

    private void queueFrame() {
        // Bound bitmap memory on slow devices while keeping accepted captures in order.
        writeSlots.acquireUninterruptibly();
        Bitmap frame = candidate;
        candidate = null;
        worker.removeCallbacks(save);
        int number = ++count;
        writer.post(() -> writeFrame(number, frame));
    }

    private void writeFrame(int number, Bitmap frame) {
        try {
            if (writeError != null) return;
            store.save(id, number, frame);
            ScreenshotDocuments.onImageSaved(context, id);
            main.post(() -> events.onSaved(number));
        } catch (IOException | RuntimeException error) {
            writeError = "无法保存截图，请检查手机剩余空间。";
            Log.e(TAG, writeError, error);
            worker.post(() -> finish(null));
        } finally {
            frame.recycle();
            writeSlots.release();
        }
    }

    private void recycleCandidate() {
        if (candidate == null) return;
        candidate.recycle();
        candidate = null;
    }

    private void detach() {
        worker.removeCallbacks(save);
        worker.removeCallbacks(sample);
        samplePending = false;
        firstFrame = null;
        if (latestImage != null) {
            latestImage.close();
            latestImage = null;
        }
        if (reader != null) {
            if (display != null) display.setSurface(null);
            reader.close();
            reader = null;
        }
        recycleCandidate();
        levels = null;
        colors = null;
        detector = null;
    }

    private void fail(String message, Exception error) {
        Log.e(TAG, message, error);
        finish(message);
    }

    private void finish(String error) {
        if (closed) return;
        closed = true;
        // Releasing the display first also handles a projection already revoked by Android.
        if (display != null) {
            display.release();
            display = null;
        }
        detach();
        if (projection != null) {
            projection.unregisterCallback(callback);
            projection.stop();
            projection = null;
        }
        writer.post(() -> {
            String result = writeError == null ? error : writeError;
            main.post(() -> events.onStopped(result));
            writerThread.quitSafely();
        });
        thread.quitSafely();
    }
}
