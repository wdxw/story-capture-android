package cn.storycapture.android;

import android.content.ContentResolver;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.ImageDecoder;
import android.net.Uri;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

final class JournalCover {
    private static final int MAX_SIDE = 640;

    static byte[] importImage(ContentResolver resolver, Uri source) throws IOException {
        Bitmap bitmap;
        if (Build.VERSION.SDK_INT >= 28) {
            bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, source), (decoder, info, ignored) -> {
                int width = info.getSize().getWidth();
                int height = info.getSize().getHeight();
                decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
                decoder.setTargetSize(scaled(width, height), scaled(height, width));
            });
        } else {
            bitmap = decodeLegacy(resolver, source);
        }
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 85, output)) {
                throw new IOException("Could not encode tag cover");
            }
            return output.toByteArray();
        } finally {
            bitmap.recycle();
        }
    }

    private static Bitmap decodeLegacy(ContentResolver resolver, Uri source) throws IOException {
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inJustDecodeBounds = true;
        try (InputStream input = resolver.openInputStream(source)) {
            BitmapFactory.decodeStream(input, null, options);
        }
        int width = options.outWidth;
        int height = options.outHeight;
        if (width < 1 || height < 1) throw new IOException("Invalid cover image");
        options.inJustDecodeBounds = false;
        options.inSampleSize = 1;
        while (Math.max(width, height) / options.inSampleSize >= MAX_SIDE * 2) {
            options.inSampleSize *= 2;
        }
        Bitmap full;
        try (InputStream input = resolver.openInputStream(source)) {
            full = BitmapFactory.decodeStream(input, null, options);
        }
        if (full == null) throw new IOException("Unreadable cover image");
        Bitmap thumbnail = null;
        try {
            thumbnail = Bitmap.createScaledBitmap(full, scaled(width, height), scaled(height, width), true);
            return thumbnail;
        } finally {
            if (thumbnail != full) full.recycle();
        }
    }

    private static int scaled(int side, int other) {
        int longest = Math.max(side, other);
        return Math.max(1, (int) ((long) side * Math.min(MAX_SIDE, longest) / longest));
    }
}
