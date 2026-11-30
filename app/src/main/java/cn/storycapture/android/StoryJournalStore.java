package cn.storycapture.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

final class StoryJournalStore extends SQLiteOpenHelper {
    record Tag(long id, String name, byte[] cover, int recordCount) {}
    record Analysis(long id, String title, String body, long updated) {}

    StoryJournalStore(Context context) {
        super(context.getApplicationContext(), "story-journal.db", null, 2);
    }

    @Override
    public void onConfigure(SQLiteDatabase database) {
        database.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        database.execSQL("""
                CREATE TABLE story_tags (
                    id INTEGER PRIMARY KEY, name TEXT NOT NULL, cover BLOB
                )
                """);
        database.execSQL("""
                CREATE TABLE story_analyses (
                    id INTEGER PRIMARY KEY, tag_id INTEGER NOT NULL REFERENCES story_tags(id),
                    title TEXT NOT NULL, body TEXT NOT NULL, updated INTEGER NOT NULL,
                    source_chat INTEGER, source_position INTEGER
                )
                """);
        database.execSQL("CREATE INDEX analyses_by_tag ON story_analyses (tag_id, updated DESC, id DESC)");
        createSourceIndex(database);
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion == 1 && newVersion == 2) {
            database.execSQL("ALTER TABLE story_analyses ADD COLUMN source_chat INTEGER");
            database.execSQL("ALTER TABLE story_analyses ADD COLUMN source_position INTEGER");
            createSourceIndex(database);
            return;
        }
        throw new IllegalStateException("No migration for story journal version " + oldVersion);
    }

    private static void createSourceIndex(SQLiteDatabase database) {
        database.execSQL("CREATE UNIQUE INDEX analyses_by_chat_turn ON story_analyses (tag_id, source_chat, source_position)");
    }

    List<Tag> tags() {
        List<Tag> tags = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("""
                SELECT id, name, cover,
                    (SELECT count(*) FROM story_analyses WHERE tag_id = story_tags.id)
                FROM story_tags ORDER BY id DESC
                """, null)) {
            while (rows.moveToNext()) tags.add(readTag(rows));
        }
        return tags;
    }

    Tag tag(long id) {
        try (Cursor rows = getReadableDatabase().rawQuery("""
                SELECT id, name, cover,
                    (SELECT count(*) FROM story_analyses WHERE tag_id = story_tags.id)
                FROM story_tags WHERE id = ?
                """, new String[]{Long.toString(id)})) {
            return rows.moveToFirst() ? readTag(rows) : null;
        }
    }

    long saveTag(long id, String name, byte[] newCover) {
        ContentValues values = new ContentValues();
        values.put("name", name);
        if (newCover != null) values.put("cover", newCover);
        return save("story_tags", id, "id = ?", new String[]{Long.toString(id)}, values);
    }

    List<Analysis> analyses(long tagId) {
        List<Analysis> entries = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().rawQuery("""
                SELECT id, title, substr(body, 1, 180), updated
                FROM story_analyses WHERE tag_id = ? ORDER BY updated DESC, id DESC
                """, new String[]{Long.toString(tagId)})) {
            while (rows.moveToNext()) entries.add(readAnalysis(rows));
        }
        return entries;
    }

    Analysis analysis(long tagId, long id) {
        try (Cursor rows = getReadableDatabase().rawQuery("""
                SELECT id, title, body, updated FROM story_analyses WHERE tag_id = ? AND id = ?
                """, new String[]{Long.toString(tagId), Long.toString(id)})) {
            return rows.moveToFirst() ? readAnalysis(rows) : null;
        }
    }

    void saveAnalysis(long tagId, long id, String title, String body) {
        save("story_analyses", id, "tag_id = ? AND id = ?",
                new String[]{Long.toString(tagId), Long.toString(id)}, analysisValues(tagId, title, body));
    }

    void archiveReply(long tagId, long chatId, int position, String title, String body) {
        SQLiteDatabase database = getWritableDatabase();
        ContentValues values = analysisValues(tagId, title, body);
        values.put("source_chat", chatId);
        values.put("source_position", position);
        if (database.insertWithOnConflict("story_analyses", null, values, SQLiteDatabase.CONFLICT_IGNORE) >= 0) return;
        try (Cursor rows = database.query("story_analyses", new String[]{"id"},
                "tag_id = ? AND source_chat = ? AND source_position = ?",
                new String[]{Long.toString(tagId), Long.toString(chatId), Integer.toString(position)}, null, null, null)) {
            if (!rows.moveToFirst()) throw new SQLException("Could not archive generated reply");
        }
    }

    private static ContentValues analysisValues(long tagId, String title, String body) {
        ContentValues values = new ContentValues();
        values.put("tag_id", tagId);
        values.put("title", title);
        values.put("body", body);
        values.put("updated", System.currentTimeMillis());
        return values;
    }

    private long save(String table, long id, String where, String[] arguments, ContentValues values) {
        SQLiteDatabase database = getWritableDatabase();
        if (id == 0) return database.insertOrThrow(table, null, values);
        if (database.update(table, values, where, arguments) != 1) throw new SQLException("Record not found");
        return id;
    }

    private static Tag readTag(Cursor row) {
        return new Tag(row.getLong(0), row.getString(1), row.getBlob(2), row.getInt(3));
    }

    private static Analysis readAnalysis(Cursor row) {
        return new Analysis(row.getLong(0), row.getString(1), row.getString(2), row.getLong(3));
    }
}
