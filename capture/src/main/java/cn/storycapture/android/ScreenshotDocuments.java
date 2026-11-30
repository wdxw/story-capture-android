package cn.storycapture.android;

import android.content.Context;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.ArrayList;
import java.util.List;

import cn.storycapture.capture.R;

public final class ScreenshotDocuments extends DocumentsProvider {
    private static final String ROOT_ID = "captures";
    private static final String[] ROOT_COLUMNS = {
            Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID, Root.COLUMN_TITLE,
            Root.COLUMN_MIME_TYPES, Root.COLUMN_FLAGS, Root.COLUMN_ICON
    };
    private static final String[] FILE_COLUMNS = {
            Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
            Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS
    };
    private SessionStore store;

    static Uri uri(Context context, String session, File image) {
        String parent = image.getParentFile().getName();
        String folder = session.equals(parent) ? session : session + "/" + parent;
        return DocumentsContract.buildDocumentUri(authority(context), folder + "/" + image.getName());
    }

    static void onImageSaved(Context context, String session) {
        String authority = authority(context);
        context.getContentResolver().notifyChange(
                DocumentsContract.buildChildDocumentsUri(authority, ROOT_ID), null);
        context.getContentResolver().notifyChange(
                DocumentsContract.buildChildDocumentsUri(authority, session), null);
    }

    private static String authority(Context context) {
        return context.getPackageName() + ".screenshots";
    }

    @Override
    public boolean onCreate() {
        store = new SessionStore(getContext());
        return true;
    }

    @Override
    public Cursor queryRoots(String[] projection) {
        MatrixCursor cursor = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Root.COLUMN_ROOT_ID, ROOT_ID);
        row.add(Root.COLUMN_DOCUMENT_ID, ROOT_ID);
        row.add(Root.COLUMN_TITLE, appLabel());
        row.add(Root.COLUMN_MIME_TYPES, "image/png");
        row.add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY);
        row.add(Root.COLUMN_ICON, R.drawable.ic_capture);
        return cursor;
    }

    @Override
    public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor cursor = fileCursor(projection);
        File file = resolve(id);
        add(cursor, id, file);
        return cursor;
    }

    @Override
    public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder)
            throws FileNotFoundException {
        if (!resolve(parent).isDirectory() && !ROOT_ID.equals(parent)) {
            throw new FileNotFoundException(parent);
        }
        MatrixCursor cursor = fileCursor(projection);
        boolean root = ROOT_ID.equals(parent);
        List<File> files;
        if (root) {
            files = store.sessions();
        } else if (parent.contains("/")) {
            files = store.stitchedImages(resolve(parent));
        } else {
            files = new ArrayList<>(store.images(parent));
            files.addAll(store.stitchBatches(parent));
        }
        for (File file : files) {
            add(cursor, root ? file.getName() : parent + "/" + file.getName(), file);
        }
        cursor.setNotificationUri(getContext().getContentResolver(),
                DocumentsContract.buildChildDocumentsUri(authority(getContext()), parent));
        return cursor;
    }

    @Override
    public ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        File file = resolve(id);
        if (!"r".equals(mode) || !file.isFile()) throw new FileNotFoundException(id);
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private MatrixCursor fileCursor(String[] projection) {
        return new MatrixCursor(projection == null ? FILE_COLUMNS : projection);
    }

    private File resolve(String id) throws FileNotFoundException {
        if (ROOT_ID.equals(id)) return store.root();
        String[] parts = id.split("/", -1);
        File file = switch (parts.length) {
            case 1 -> store.session(parts[0]);
            case 2 -> parts[1].endsWith(".png") ? store.image(parts[0], parts[1])
                    : store.stitchBatch(parts[0], parts[1]);
            case 3 -> store.stitchedImage(parts[0], parts[1], parts[2]);
            default -> null;
        };
        if (file == null || !file.exists()) throw new FileNotFoundException(id);
        return file;
    }

    private void add(MatrixCursor cursor, String id, File file) {
        boolean root = ROOT_ID.equals(id);
        boolean folder = root || file.isDirectory();
        CharSequence title = root ? appLabel()
                : !folder ? file.getName()
                : id.contains("/") ? SessionStore.stitchTitle(file.getName()) : SessionStore.title(id);
        MatrixCursor.RowBuilder row = cursor.newRow();
        row.add(Document.COLUMN_DOCUMENT_ID, id);
        row.add(Document.COLUMN_DISPLAY_NAME, title);
        row.add(Document.COLUMN_MIME_TYPE, folder ? Document.MIME_TYPE_DIR : "image/png");
        row.add(Document.COLUMN_SIZE, folder ? null : file.length());
        row.add(Document.COLUMN_LAST_MODIFIED, file.lastModified());
        row.add(Document.COLUMN_FLAGS, 0);
    }

    private CharSequence appLabel() {
        Context context = getContext();
        return context.getApplicationInfo().loadLabel(context.getPackageManager());
    }
}
