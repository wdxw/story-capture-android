package cn.storycapture.android;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class StoryChatStore extends SQLiteOpenHelper {
    record Images(String batch, String names, String label) {
        List<String> files() { return names.isEmpty() ? Collections.emptyList() : Arrays.asList(names.split(",")); }
    }

    record Chat(long id, String session, StoryApi.Endpoint endpoint, Images images, String title, long updated) {}

    record Reply(String question, String answer, String model, boolean high, boolean incomplete) {}

    private record Archive(long chat, int position, String session, String answer, boolean incomplete) {}

    private static final String[] CHAT_COLUMNS = {"id", "session", "protocol", "base", "workspace", "batch",
            "images", "image_label", "title", "updated"};
    private static final String[] REPLY_COLUMNS = {"question", "answer", "model", "high", "incomplete"};

    StoryChatStore(Context context) {
        super(context.getApplicationContext(), "story-chats.db", null, 2);
    }

    @Override public void onConfigure(SQLiteDatabase database) {
        database.setForeignKeyConstraintsEnabled(true);
    }

    @Override public void onCreate(SQLiteDatabase database) {
        database.execSQL("""
                CREATE TABLE conversations (
                    id INTEGER PRIMARY KEY, session TEXT NOT NULL, tag_id INTEGER NOT NULL DEFAULT 0, protocol TEXT NOT NULL,
                    base TEXT NOT NULL, workspace TEXT NOT NULL, batch TEXT, images TEXT NOT NULL,
                    image_label TEXT NOT NULL, title TEXT NOT NULL, updated INTEGER NOT NULL
                )
                """);
        createContextIndex(database);
        database.execSQL("""
                CREATE TABLE chat_replies (
                    chat_id INTEGER NOT NULL REFERENCES conversations(id), position INTEGER NOT NULL,
                    question TEXT NOT NULL, answer TEXT NOT NULL, model TEXT NOT NULL,
                    high INTEGER NOT NULL, incomplete INTEGER NOT NULL, archived INTEGER NOT NULL DEFAULT 0,
                    PRIMARY KEY(chat_id, position)
                )
                """);
    }

    @Override public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion == 1 && newVersion == 2) {
            database.execSQL("ALTER TABLE conversations ADD COLUMN tag_id INTEGER NOT NULL DEFAULT 0");
            database.execSQL("ALTER TABLE chat_replies ADD COLUMN archived INTEGER NOT NULL DEFAULT 0");
            database.execSQL("DROP INDEX IF EXISTS conversations_by_session");
            createContextIndex(database);
            return;
        }
        throw new IllegalStateException("No migration for story chats version " + oldVersion);
    }

    private static void createContextIndex(SQLiteDatabase database) {
        database.execSQL("CREATE INDEX conversations_by_context ON conversations (tag_id, session, updated DESC, id DESC)");
    }

    Chat latest(String session, long tag) {
        try (Cursor rows = getReadableDatabase().query("conversations", CHAT_COLUMNS, "session = ? AND tag_id = ?",
                new String[]{session, Long.toString(tag)}, null, null, "updated DESC, id DESC", "1")) {
            return rows.moveToFirst() ? readChat(rows) : null;
        }
    }

    Chat chat(String session, long tag, long id) {
        try (Cursor rows = getReadableDatabase().query("conversations", CHAT_COLUMNS, "session = ? AND tag_id = ? AND id = ?",
                new String[]{session, Long.toString(tag), Long.toString(id)}, null, null, null)) {
            return rows.moveToFirst() ? readChat(rows) : null;
        }
    }

    List<Chat> chats(String session, long tag) {
        List<Chat> chats = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().query("conversations", CHAT_COLUMNS, "session = ? AND tag_id = ?",
                new String[]{session, Long.toString(tag)}, null, null, "updated DESC, id DESC")) {
            while (rows.moveToNext()) chats.add(readChat(rows));
        }
        return chats;
    }

    List<Reply> replies(long id) {
        List<Reply> replies = new ArrayList<>();
        try (Cursor rows = getReadableDatabase().query("chat_replies", REPLY_COLUMNS, "chat_id = ?",
                new String[]{Long.toString(id)}, null, null, "position")) {
            while (rows.moveToNext()) {
                replies.add(new Reply(rows.getString(0), rows.getString(1), rows.getString(2),
                        rows.getInt(3) != 0, rows.getInt(4) != 0));
            }
        }
        return replies;
    }

    Chat append(String session, long tag, Chat chat, StoryApi.Endpoint endpoint, Images images, int position, Reply reply) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            long now = System.currentTimeMillis();
            Chat saved;
            if (chat == null) {
                String title = reply.question().trim().replaceAll("\\s+", " ");
                int characters = title.codePointCount(0, title.length());
                if (characters > 44) title = title.substring(0, title.offsetByCodePoints(0, 44)) + "…";
                ContentValues header = new ContentValues();
                header.put("session", session);
                header.put("tag_id", tag);
                header.put("protocol", endpoint.protocol().name());
                header.put("base", endpoint.base());
                header.put("workspace", endpoint.workspace());
                header.put("batch", images.batch());
                header.put("images", images.names());
                header.put("image_label", images.label());
                header.put("title", title);
                header.put("updated", now);
                long id = database.insertOrThrow("conversations", null, header);
                saved = new Chat(id, session, endpoint, images, title, now);
            } else {
                long count = DatabaseUtils.longForQuery(database, "SELECT count(*) FROM chat_replies WHERE chat_id = ?",
                        new String[]{Long.toString(chat.id())});
                if (count != position) throw new SQLException("Conversation was updated in another window");
                ContentValues header = new ContentValues();
                header.put("updated", now);
                if (database.update("conversations", header, "id = ? AND session = ? AND tag_id = ?",
                        new String[]{Long.toString(chat.id()), session, Long.toString(tag)}) != 1) {
                    throw new SQLException("Missing conversation");
                }
                saved = new Chat(chat.id(), session, chat.endpoint(), chat.images(), chat.title(), now);
            }
            ContentValues values = new ContentValues();
            values.put("chat_id", saved.id());
            values.put("position", position);
            values.put("question", reply.question());
            values.put("answer", reply.answer());
            values.put("model", reply.model());
            values.put("high", reply.high() ? 1 : 0);
            values.put("incomplete", reply.incomplete() ? 1 : 0);
            database.insertOrThrow("chat_replies", null, values);
            database.setTransactionSuccessful();
            return saved;
        } finally {
            database.endTransaction();
        }
    }

    void archiveToTag(Context context, StoryJournalStore journal, long tag) {
        SQLiteDatabase database = getWritableDatabase();
        List<Archive> pending = new ArrayList<>();
        try (Cursor rows = database.rawQuery("""
                SELECT r.chat_id, r.position, c.session, r.answer, r.incomplete
                FROM conversations c JOIN chat_replies r ON r.chat_id = c.id
                WHERE c.tag_id = ? AND r.archived = 0 ORDER BY r.chat_id, r.position
                """, new String[]{Long.toString(tag)})) {
            while (rows.moveToNext()) pending.add(new Archive(rows.getLong(0), rows.getInt(1), rows.getString(2),
                    rows.getString(3), rows.getInt(4) != 0));
        }
        ContentValues done = new ContentValues();
        done.put("archived", 1);
        for (Archive reply : pending) {
            String title = replyTitle(context, reply.session(), reply.position() + 1);
            if (reply.incomplete()) title += "（部分）";
            journal.archiveReply(tag, reply.chat(), reply.position(), title, reply.answer());
            database.update("chat_replies", done, "chat_id = ? AND position = ?",
                    new String[]{Long.toString(reply.chat()), Integer.toString(reply.position())});
        }
    }

    static String replyTitle(Context context, String session, int number) {
        return session.isEmpty() ? context.getString(R.string.chat_text_reply_title, number)
                : context.getString(R.string.chat_reply_title, SessionStore.title(session), number);
    }

    private static Chat readChat(Cursor row) {
        return new Chat(row.getLong(0), row.getString(1), new StoryApi.Endpoint(
                StoryApi.Protocol.valueOf(row.getString(2)), row.getString(3), row.getString(4)),
                new Images(row.getString(5), row.getString(6), row.getString(7)), row.getString(8), row.getLong(9));
    }
}
