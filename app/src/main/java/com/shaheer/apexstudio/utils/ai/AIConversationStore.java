package com.shaheer.apexstudio.utils.ai;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public final class AIConversationStore extends SQLiteOpenHelper {

    private static final String DATABASE_NAME = "ai_conversations.db";
    private static final int DATABASE_VERSION = 4;
    private static final String CONVERSATIONS = "conversations";
    private static final String MESSAGES = "messages";
    private static final String ATTACHMENTS = "attachments";
    private static final String AGENT_TRANSCRIPTS = "agent_transcripts";

    public static final String MODE_CHAT = "chat";
    public static final String MODE_AGENT = "agent";
    public static final String STATE_COMPLETE = "complete";
    public static final String STATE_STREAMING = "streaming";
    public static final String STATE_CANCELLED = "cancelled";
    public static final String STATE_FAILED = "failed";
    public static final String STATE_INTERRUPTED = "interrupted";

    public static final class Conversation {
        public final String id;
        public final String title;
        public final String provider;
        public final String modelId;
        public final String modelName;
        public final String mode;
        public final String projectPath;
        public final long createdAt;
        public final long updatedAt;

        public Conversation(String id, String title, String provider, String modelId,
                           String modelName, String mode, String projectPath,
                           long createdAt, long updatedAt) {
            this.id = id;
            this.title = title;
            this.provider = provider;
            this.modelId = modelId;
            this.modelName = modelName;
            this.mode = mode;
            this.projectPath = projectPath == null ? "" : projectPath;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
        }

        public Conversation(String id, String title, String provider, String modelId,
                            String modelName, String mode, long createdAt, long updatedAt) {
            this(id, title, provider, modelId, modelName, mode, "", createdAt, updatedAt);
        }
    }

    public static final class AttachmentDraft {
        public final String uri;
        public final String displayName;
        public final String mimeType;
        public final long sizeBytes;

        public AttachmentDraft(String uri, String displayName, String mimeType, long sizeBytes) {
            this.uri = requireText(uri, "attachment URI");
            this.displayName = displayName == null || displayName.trim().isEmpty()
                    ? "Attachment" : displayName.trim();
            this.mimeType = mimeType == null || mimeType.trim().isEmpty()
                    ? "application/octet-stream" : mimeType.trim();
            this.sizeBytes = Math.max(-1L, sizeBytes);
        }
    }

    public static final class Attachment {
        public final String id;
        public final String messageId;
        public final String uri;
        public final String displayName;
        public final String mimeType;
        public final long sizeBytes;
        public final long createdAt;

        Attachment(String id, String messageId, String uri, String displayName,
                   String mimeType, long sizeBytes, long createdAt) {
            this.id = id;
            this.messageId = messageId;
            this.uri = uri;
            this.displayName = displayName;
            this.mimeType = mimeType;
            this.sizeBytes = sizeBytes;
            this.createdAt = createdAt;
        }
    }

    public static final class Message {
        public final String id;
        public final String conversationId;
        public final String role;
        public final String content;
        public final String state;
        public final String error;
        public final long createdAt;
        public final long position;

        public Message(String id, String conversationId, String role, String content,
                       String state, String error, long createdAt, long position) {
            this.id = id;
            this.conversationId = conversationId;
            this.role = role;
            this.content = content;
            this.state = state;
            this.error = error;
            this.createdAt = createdAt;
            this.position = position;
        }
    }

    public synchronized List<Attachment> addAttachments(String messageId,
                                                          List<AttachmentDraft> drafts,
                                                          long now) {
            if (messageId == null || drafts == null || drafts.isEmpty()) return new ArrayList<>();
            SQLiteDatabase database = getWritableDatabase();
            database.beginTransaction();
            try {
                List<Attachment> attachments = new ArrayList<>(drafts.size());
                for (AttachmentDraft draft : drafts) {
                    if (draft == null) continue;
                    String id = UUID.randomUUID().toString();
                    ContentValues values = new ContentValues();
                    values.put("id", id);
                    values.put("message_id", messageId);
                    values.put("uri", draft.uri);
                    values.put("display_name", draft.displayName);
                    values.put("mime_type", draft.mimeType);
                    values.put("size_bytes", draft.sizeBytes);
                    values.put("created_at", now);
                    database.insertOrThrow(ATTACHMENTS, null, values);
                    attachments.add(new Attachment(id, messageId, draft.uri,
                            draft.displayName, draft.mimeType, draft.sizeBytes, now));
                }
                database.setTransactionSuccessful();
                return attachments;
            } finally {
                database.endTransaction();
            }
        }

    public synchronized List<Attachment> listAttachments(String conversationId) {
        List<Attachment> attachments = new ArrayList<>();
        String sql = "SELECT a.* FROM " + ATTACHMENTS + " a JOIN " + MESSAGES
                + " m ON m.id=a.message_id WHERE m.conversation_id=? ORDER BY m.position, a.created_at";
        try (Cursor cursor = getReadableDatabase().rawQuery(sql,
                new String[]{conversationId})) {
            while (cursor.moveToNext()) {
                attachments.add(readAttachment(cursor));
            }
        }
        return attachments;
    }

    private static Attachment readAttachment(Cursor cursor) {
        return new Attachment(cursor.getString(cursor.getColumnIndexOrThrow("id")),
                cursor.getString(cursor.getColumnIndexOrThrow("message_id")),
                cursor.getString(cursor.getColumnIndexOrThrow("uri")),
                cursor.getString(cursor.getColumnIndexOrThrow("display_name")),
                cursor.getString(cursor.getColumnIndexOrThrow("mime_type")),
                cursor.getLong(cursor.getColumnIndexOrThrow("size_bytes")),
                cursor.getLong(cursor.getColumnIndexOrThrow("created_at")));
    }

    public AIConversationStore(Context context) {
        this(context, DATABASE_NAME);
    }

    AIConversationStore(Context context, String databaseName) {
        super(context.getApplicationContext(), databaseName, null, DATABASE_VERSION);
    }

    @Override
    public void onConfigure(SQLiteDatabase database) {
        super.onConfigure(database);
        database.setForeignKeyConstraintsEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase database) {
        createVersionOneSchema(database);
        upgradeToVersionTwo(database);
        upgradeToVersionThree(database);
        upgradeToVersionFour(database);
    }

    @Override
    public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        if (oldVersion < 1) createVersionOneSchema(database);
        if (oldVersion < 2) upgradeToVersionTwo(database);
        if (oldVersion < 3) upgradeToVersionThree(database);
        if (oldVersion < 4) upgradeToVersionFour(database);
        if (newVersion > DATABASE_VERSION) {
            throw new IllegalStateException("Unsupported AI conversation database version.");
        }
    }

    public synchronized Conversation createConversation(String title, String provider,
                                                         String modelId, String modelName,
                                                         String mode, long now) {
        return createConversation(title, provider, modelId, modelName, mode, "", now);
    }

    public synchronized Conversation createConversation(String title, String provider,
                                                         String modelId, String modelName,
                                                         String mode, String projectPath,
                                                         long now) {
        SQLiteDatabase database = getWritableDatabase();
        String id = UUID.randomUUID().toString();
        ContentValues values = new ContentValues();
        values.put("id", id);
        values.put("title", normalizeTitle(title));
        values.put("provider", requireText(provider, "provider"));
        values.put("model_id", requireText(modelId, "model ID"));
        values.put("model_name", modelName == null ? "" : modelName);
        values.put("mode", normalizeMode(mode));
        values.put("project_path", projectPath == null ? "" : projectPath);
        values.put("created_at", now);
        values.put("updated_at", now);
        database.insertOrThrow(CONVERSATIONS, null, values);
        return getConversation(id);
    }

    public synchronized Conversation getConversation(String id) {
        if (id == null) return null;
        try (Cursor cursor = getReadableDatabase().query(CONVERSATIONS, null, "id=?",
                new String[]{id}, null, null, null, "1")) {
            return cursor.moveToFirst() ? readConversation(cursor) : null;
        }
    }

    public synchronized List<Conversation> listConversations(String query, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 500));
        SQLiteDatabase database = getReadableDatabase();
        String selection = null;
        String[] selectionArgs = null;
        String trimmed = query == null ? "" : query.trim();
        if (!trimmed.isEmpty()) {
            String pattern = "%" + escapeLike(trimmed.toLowerCase(Locale.ROOT)) + "%";
            selection = "lower(title) LIKE ? ESCAPE '\\' OR EXISTS (SELECT 1 FROM messages "
                    + "WHERE messages.conversation_id=conversations.id AND "
                    + "lower(messages.content) LIKE ? ESCAPE '\\')";
            selectionArgs = new String[]{pattern, pattern};
        }
        List<Conversation> conversations = new ArrayList<>();
        try (Cursor cursor = database.query(CONVERSATIONS, null, selection, selectionArgs,
                null, null, "updated_at DESC, created_at DESC", String.valueOf(boundedLimit))) {
            while (cursor.moveToNext()) conversations.add(readConversation(cursor));
        }
        return conversations;
    }

    public synchronized List<Message> listMessages(String conversationId, int limit, int offset) {
        int boundedLimit = Math.max(1, Math.min(limit, 2000));
        List<Message> messages = new ArrayList<>();
        try (Cursor cursor = getReadableDatabase().query(MESSAGES, null, "conversation_id=?",
                new String[]{conversationId}, null, null, "position ASC",
                boundedLimit + " OFFSET " + Math.max(0, offset))) {
            while (cursor.moveToNext()) messages.add(readMessage(cursor));
        }
        return messages;
    }

    public synchronized Message addMessage(String conversationId, String role, String content,
                                           String state, String error, long now) {
        SQLiteDatabase database = getWritableDatabase();
        database.beginTransaction();
        try {
            long position;
            try (Cursor cursor = database.rawQuery(
                    "SELECT COALESCE(MAX(position), -1) + 1 FROM messages "
                            + "WHERE conversation_id=?",
                    new String[]{conversationId})) {
                if (!cursor.moveToFirst()) throw new IllegalStateException("Unable to sequence message.");
                position = cursor.getLong(0);
            }
            String id = UUID.randomUUID().toString();
            ContentValues values = new ContentValues();
            values.put("id", id);
            values.put("conversation_id", conversationId);
            values.put("role", requireText(role, "message role"));
            values.put("content", content == null ? "" : content);
            values.put("state", normalizeState(state));
            values.put("error", error);
            values.put("created_at", now);
            values.put("position", position);
            database.insertOrThrow(MESSAGES, null, values);
            ContentValues conversation = new ContentValues();
            conversation.put("updated_at", now);
            if ("user".equals(role) && position == 0) {
                conversation.put("title", normalizeTitle(content));
            }
            database.update(CONVERSATIONS, conversation, "id=?",
                    new String[]{conversationId});
            database.setTransactionSuccessful();
            return new Message(id, conversationId, role, content == null ? "" : content,
                    normalizeState(state), error, now, position);
        } finally {
            database.endTransaction();
        }
    }

    public synchronized void updateMessage(String messageId, String content, String state,
                                           String error, long now) {
        ContentValues values = new ContentValues();
        values.put("content", content == null ? "" : content);
        values.put("state", normalizeState(state));
        values.put("error", error);
        getWritableDatabase().update(MESSAGES, values, "id=?", new String[]{messageId});
        try (Cursor cursor = getReadableDatabase().query(MESSAGES,
                new String[]{"conversation_id"}, "id=?", new String[]{messageId},
                null, null, null, "1")) {
            if (cursor.moveToFirst()) {
                ContentValues conversation = new ContentValues();
                conversation.put("updated_at", now);
                getWritableDatabase().update(CONVERSATIONS, conversation, "id=?",
                        new String[]{cursor.getString(0)});
            }
        }
    }

    public synchronized void deleteMessagesAfter(String conversationId, long position) {
        getWritableDatabase().delete(MESSAGES, "conversation_id=? AND position>?",
                new String[]{conversationId, Long.toString(position)});
    }

    public synchronized void renameConversation(String id, String title, long now) {
        ContentValues values = new ContentValues();
        values.put("title", normalizeTitle(title));
        values.put("updated_at", now);
        if (getWritableDatabase().update(CONVERSATIONS, values, "id=?",
                new String[]{id}) == 0) {
            throw new IllegalArgumentException("The selected conversation no longer exists.");
        }
    }

    public synchronized void deleteConversation(String id) {
        getWritableDatabase().delete(CONVERSATIONS, "id=?", new String[]{id});
    }

    public synchronized void deleteAllConversations() {
        getWritableDatabase().delete(CONVERSATIONS, null, null);
    }

    public synchronized void saveAgentTranscript(String conversationId, String transcript,
                                                 long now) {
        if (conversationId == null || conversationId.trim().isEmpty()
                || transcript == null || transcript.length() > 4 * 1024 * 1024) {
            throw new IllegalArgumentException("The Agent transcript is invalid or too large.");
        }
        ContentValues values = new ContentValues();
        values.put("conversation_id", conversationId);
        values.put("transcript_json", transcript);
        values.put("updated_at", now);
        getWritableDatabase().insertWithOnConflict(AGENT_TRANSCRIPTS, null, values,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    public synchronized String loadAgentTranscript(String conversationId) {
        if (conversationId == null) return null;
        try (Cursor cursor = getReadableDatabase().query(AGENT_TRANSCRIPTS,
                new String[]{"transcript_json"}, "conversation_id=?",
                new String[]{conversationId}, null, null, null, "1")) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    public synchronized void markInterruptedMessages(String conversationId) {
        ContentValues values = new ContentValues();
        values.put("state", STATE_INTERRUPTED);
        values.put("error", "Generation was interrupted before completion.");
        getWritableDatabase().update(MESSAGES, values,
                "conversation_id=? AND state=?", new String[]{conversationId, STATE_STREAMING});
    }

    private static void createVersionOneSchema(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE conversations ("
                + "id TEXT PRIMARY KEY NOT NULL, title TEXT NOT NULL, "
                + "provider TEXT NOT NULL, model_id TEXT NOT NULL, model_name TEXT NOT NULL, "
                + "created_at INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
        database.execSQL("CREATE TABLE messages ("
                + "id TEXT PRIMARY KEY NOT NULL, conversation_id TEXT NOT NULL, "
                + "role TEXT NOT NULL, content TEXT NOT NULL, created_at INTEGER NOT NULL, "
                + "position INTEGER NOT NULL, FOREIGN KEY(conversation_id) "
                + "REFERENCES conversations(id) ON DELETE CASCADE)");
        database.execSQL("CREATE INDEX messages_conversation_position "
                + "ON messages(conversation_id, position)");
        database.execSQL("CREATE INDEX conversations_updated "
                + "ON conversations(updated_at DESC)");
    }

    private static void upgradeToVersionTwo(SQLiteDatabase database) {
        database.execSQL("ALTER TABLE conversations ADD COLUMN mode TEXT NOT NULL DEFAULT 'chat'");
        database.execSQL("ALTER TABLE messages ADD COLUMN state TEXT NOT NULL DEFAULT 'complete'");
        database.execSQL("ALTER TABLE messages ADD COLUMN error TEXT");
    }

    private static void upgradeToVersionThree(SQLiteDatabase database) {
        database.execSQL("ALTER TABLE conversations ADD COLUMN project_path TEXT NOT NULL DEFAULT ''");
        database.execSQL("CREATE TABLE " + ATTACHMENTS + " ("
                + "id TEXT PRIMARY KEY NOT NULL, message_id TEXT NOT NULL, uri TEXT NOT NULL, "
                + "display_name TEXT NOT NULL, mime_type TEXT NOT NULL, size_bytes INTEGER NOT NULL, "
                + "created_at INTEGER NOT NULL, FOREIGN KEY(message_id) REFERENCES messages(id) "
                + "ON DELETE CASCADE)");
        database.execSQL("CREATE INDEX attachments_message ON " + ATTACHMENTS
                + "(message_id, created_at)");
    }

    private static void upgradeToVersionFour(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE " + AGENT_TRANSCRIPTS + " ("
                + "conversation_id TEXT PRIMARY KEY NOT NULL, transcript_json TEXT NOT NULL, "
                + "updated_at INTEGER NOT NULL, FOREIGN KEY(conversation_id) "
                + "REFERENCES conversations(id) ON DELETE CASCADE)");
    }

    private static Conversation readConversation(Cursor cursor) {
        return new Conversation(cursor.getString(cursor.getColumnIndexOrThrow("id")),
                cursor.getString(cursor.getColumnIndexOrThrow("title")),
                cursor.getString(cursor.getColumnIndexOrThrow("provider")),
                cursor.getString(cursor.getColumnIndexOrThrow("model_id")),
                cursor.getString(cursor.getColumnIndexOrThrow("model_name")),
                cursor.getString(cursor.getColumnIndexOrThrow("mode")),
                cursor.getString(cursor.getColumnIndexOrThrow("project_path")),
                cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                cursor.getLong(cursor.getColumnIndexOrThrow("updated_at")));
    }

    private static Message readMessage(Cursor cursor) {
        return new Message(cursor.getString(cursor.getColumnIndexOrThrow("id")),
                cursor.getString(cursor.getColumnIndexOrThrow("conversation_id")),
                cursor.getString(cursor.getColumnIndexOrThrow("role")),
                cursor.getString(cursor.getColumnIndexOrThrow("content")),
                cursor.getString(cursor.getColumnIndexOrThrow("state")),
                cursor.getString(cursor.getColumnIndexOrThrow("error")),
                cursor.getLong(cursor.getColumnIndexOrThrow("created_at")),
                cursor.getLong(cursor.getColumnIndexOrThrow("position")));
    }

    private static String normalizeTitle(String title) {
        if (title == null || title.trim().isEmpty()) return "New conversation";
        String normalized = title.trim().replaceAll("\\s+", " ");
        return normalized.length() > 80 ? normalized.substring(0, 77) + "..." : normalized;
    }

    private static String normalizeMode(String mode) {
        return MODE_AGENT.equals(mode) ? MODE_AGENT : MODE_CHAT;
    }

    private static String normalizeState(String state) {
        if (STATE_STREAMING.equals(state) || STATE_CANCELLED.equals(state)
                || STATE_FAILED.equals(state) || STATE_INTERRUPTED.equals(state)) return state;
        return STATE_COMPLETE;
    }

    private static String requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException("A " + field + " is required.");
        }
        return value.trim();
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }
}
