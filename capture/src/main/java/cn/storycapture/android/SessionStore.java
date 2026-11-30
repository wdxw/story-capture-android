package cn.storycapture.android;

import android.content.Context;
import android.graphics.Bitmap;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Pattern;

final class SessionStore {
    private static final Pattern SESSION = Pattern.compile("[0-9]{8}-[0-9]{6}-[0-9]{3}-[a-f0-9]{8}");
    private static final Pattern IMAGE = Pattern.compile("[0-9]{6}\\.png");
    private static final Pattern STITCH_BATCH = Pattern.compile("long-[0-9]{6}-[0-9]{6}");
    private static final Pattern STITCH_IMAGE = Pattern.compile("long-[0-9]{6}-[0-9]{6}\\.png");
    private final File root;

    SessionStore(Context context) {
        root = new File(context.getFilesDir(), "story-sessions");
    }

    String newId() {
        return new SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.ROOT).format(new Date())
                + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    void save(String id, int number, Bitmap bitmap) throws IOException {
        File folder = session(id);
        if (!folder.isDirectory() && !folder.mkdirs()) {
            throw new IOException("Could not create session directory");
        }
        File target = new File(folder, String.format(Locale.ROOT, "%06d.png", number));
        File temporary = new File(folder, target.getName() + ".tmp");
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw new IOException("Could not encode screenshot");
                }
            }
            if (!temporary.renameTo(target)) throw new IOException("Could not save screenshot");
        } finally {
            temporary.delete();
        }
    }

    File root() {
        return root;
    }

    File session(String id) {
        if (id == null || !SESSION.matcher(id).matches()) return null;
        return new File(root, id);
    }

    File image(String id, String name) {
        File folder = session(id);
        if (folder == null || !IMAGE.matcher(name).matches()) return null;
        return new File(folder, name);
    }

    File stitchBatch(String id, String name) {
        File folder = session(id);
        if (folder == null || !STITCH_BATCH.matcher(name).matches()) return null;
        return new File(folder, name);
    }

    File stitchedImage(String id, String batch, String name) {
        File folder = stitchBatch(id, batch);
        if (folder == null || !STITCH_IMAGE.matcher(name).matches()) return null;
        return new File(folder, name);
    }

    List<File> sessions() {
        File[] folders = root.listFiles(file -> file.isDirectory() && session(file.getName()) != null);
        if (folders == null) return new ArrayList<>();
        Arrays.sort(folders, (first, second) -> second.getName().compareTo(first.getName()));
        ArrayList<File> result = new ArrayList<>();
        for (File folder : folders) {
            if (!images(folder.getName()).isEmpty()) result.add(folder);
        }
        return result;
    }

    List<File> images(String id) {
        File folder = session(id);
        File[] frames = folder == null ? null
                : folder.listFiles(file -> file.isFile() && IMAGE.matcher(file.getName()).matches());
        if (frames == null) return new ArrayList<>();
        Arrays.sort(frames);
        return Arrays.asList(frames);
    }

    List<File> stitchBatches(String id) {
        File folder = session(id);
        File[] batches = folder == null ? null
                : folder.listFiles(file -> file.isDirectory() && STITCH_BATCH.matcher(file.getName()).matches());
        if (batches == null) return Collections.emptyList();
        Arrays.sort(batches, (first, second) -> Long.compare(second.lastModified(), first.lastModified()));
        return Arrays.asList(batches);
    }

    List<File> stitchedImages(File batch) {
        File[] frames = batch.listFiles(file -> file.isFile() && STITCH_IMAGE.matcher(file.getName()).matches());
        if (frames == null) return Collections.emptyList();
        Arrays.sort(frames);
        return Arrays.asList(frames);
    }

    static String stitchTitle(String batch) {
        return "长图（每张 " + Integer.parseInt(batch.substring(5, 11)) + " 张，共 "
                + Integer.parseInt(batch.substring(12)) + " 张原图）";
    }

    static String title(String id) {
        return id.substring(0, 4) + "-" + id.substring(4, 6) + "-" + id.substring(6, 8) + "  "
                + id.substring(9, 11) + ":" + id.substring(11, 13) + ":" + id.substring(13, 15);
    }
}
