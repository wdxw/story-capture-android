package cn.storycapture.android;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

final class LongImageStitcher {
    static final int MAX_GROUP_SIZE = 999_999;
    private static final int MAX_EDGE = 16_384;
    private static final long MAX_PIXELS = 8_000_000L;

    private record Size(int width, int height) {}

    static synchronized int stitch(SessionStore store, String session, List<File> frames, int groupSize)
            throws IOException {
        if (frames.isEmpty() || groupSize < 1 || groupSize > MAX_GROUP_SIZE) {
            throw new IllegalArgumentException("Invalid stitch inputs");
        }
        String name = String.format(Locale.ROOT, "long-%06d-%06d", groupSize, frames.size());
        File batch = store.stitchBatch(session, name);
        if (batch == null) throw new IOException("Missing session");
        if (batch.isDirectory()) {
            batch.setLastModified(System.currentTimeMillis());
            return store.stitchedImages(batch).size();
        }

        // Publish the entire batch at once, so sharing never sees a partially written result.
        File pending = Files.createTempDirectory(batch.getParentFile().toPath(), ".long-").toFile();
        try {
            int count = 0;
            for (int first = 0; first < frames.size(); first += groupSize) {
                int end = Math.min(first + groupSize, frames.size());
                List<File> group = frames.subList(first, end);
                String firstNumber = frames.get(first).getName().substring(0, 6);
                String lastNumber = frames.get(end - 1).getName().substring(0, 6);
                write(group, new File(pending, "long-" + firstNumber + "-" + lastNumber + ".png"));
                count++;
            }
            Files.move(pending.toPath(), batch.toPath(), StandardCopyOption.ATOMIC_MOVE);
            return count;
        } finally {
            File[] unfinished = pending.listFiles();
            if (unfinished != null) {
                for (File file : unfinished) file.delete();
                pending.delete();
            }
        }
    }

    private static void write(List<File> frames, File destination) throws IOException {
        if (frames.size() > MAX_EDGE) throw new IOException("Too many screenshots for a single PNG");
        List<Size> sizes = new ArrayList<>(frames.size());
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        int widest = 0;
        long totalHeight = 0;
        for (File file : frames) {
            BitmapFactory.decodeFile(file.getPath(), bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw new IOException("Unreadable screenshot " + file.getName());
            }
            sizes.add(new Size(bounds.outWidth, bounds.outHeight));
            widest = Math.max(widest, bounds.outWidth);
            totalHeight += bounds.outHeight;
        }
        // Keep original resolution when possible. For oversized groups all frames use the same scale.
        double scale = Math.min(1, Math.min((double) MAX_EDGE / Math.max(widest, totalHeight),
                Math.sqrt(MAX_PIXELS / ((double) widest * totalHeight))));
        int width = scaled(widest, scale);
        int height = 0;
        for (Size size : sizes) height += scaled(size.height(), scale);
        if (height > MAX_EDGE || (long) width * height > MAX_PIXELS) {
            throw new IOException("The group is too large to stitch safely");
        }

        Bitmap result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        try {
            Canvas canvas = new Canvas(result);
            Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
            BitmapFactory.Options sourceOptions = new BitmapFactory.Options();
            sourceOptions.inSampleSize = 1;
            while (scale * sourceOptions.inSampleSize <= 0.5) sourceOptions.inSampleSize *= 2;
            int top = 0;
            for (int i = 0; i < frames.size(); i++) {
                int itemWidth = scaled(sizes.get(i).width(), scale);
                int itemHeight = scaled(sizes.get(i).height(), scale);
                int left = (width - itemWidth) / 2;
                Bitmap source = BitmapFactory.decodeFile(frames.get(i).getPath(), sourceOptions);
                if (source == null) throw new IOException("Unreadable screenshot " + frames.get(i).getName());
                try {
                    canvas.drawBitmap(source, null, new Rect(left, top, left + itemWidth, top + itemHeight), paint);
                } finally {
                    source.recycle();
                }
                top += itemHeight;
            }
            try (FileOutputStream output = new FileOutputStream(destination)) {
                if (!result.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("Could not encode long image");
                }
            }
        } finally {
            result.recycle();
        }
    }

    private static int scaled(int dimension, double scale) {
        return Math.max(1, (int) (dimension * scale));
    }
}
