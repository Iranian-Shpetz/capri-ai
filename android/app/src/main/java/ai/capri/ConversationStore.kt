package ai.capri

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

class ConversationStore(context: Context) :
    SQLiteOpenHelper(context, DATABASE_NAME, null, DATABASE_VERSION) {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE conversations (
                id TEXT PRIMARY KEY NOT NULL,
                title TEXT NOT NULL,
                created_at TEXT NOT NULL,
                updated_at TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation_id TEXT NOT NULL,
                role TEXT NOT NULL CHECK (role IN ('user', 'assistant')),
                content TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP,
                FOREIGN KEY (conversation_id) REFERENCES conversations(id) ON DELETE CASCADE
            )
            """.trimIndent()
        )
        db.execSQL(
            "CREATE INDEX messages_conversation_idx ON messages(conversation_id, id)"
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun replaceConversations(records: List<ConversationSummary>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            records.forEach { upsertConversation(db, it) }
            val retainedIds = records.mapTo(mutableSetOf()) { it.id }
            val existingIds = mutableListOf<String>()
            db.rawQuery("SELECT id FROM conversations", null).use { cursor ->
                while (cursor.moveToNext()) existingIds += cursor.getString(0)
            }
            existingIds.filterNot { it in retainedIds }.forEach { id ->
                db.delete("conversations", "id = ?", arrayOf(id))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun saveConversation(record: ConversationSummary) {
        upsertConversation(writableDatabase, record)
    }

    fun conversations(): List<ConversationSummary> {
        val result = mutableListOf<ConversationSummary>()
        readableDatabase.query(
            "conversations",
            arrayOf("id", "title", "created_at", "updated_at"),
            null,
            null,
            null,
            null,
            "updated_at DESC, created_at DESC"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += ConversationSummary(
                    id = cursor.getString(0),
                    title = cursor.getString(1),
                    created_at = cursor.getString(2),
                    updated_at = cursor.getString(3)
                )
            }
        }
        return result
    }

    fun messages(conversationId: String): List<StoredMessage> {
        val result = mutableListOf<StoredMessage>()
        readableDatabase.query(
            "messages",
            arrayOf("role", "content", "created_at"),
            "conversation_id = ?",
            arrayOf(conversationId),
            null,
            null,
            "id"
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result += StoredMessage(
                    role = cursor.getString(0),
                    content = cursor.getString(1),
                    created_at = cursor.getString(2)
                )
            }
        }
        return result
    }

    fun replaceMessages(conversationId: String, records: List<StoredMessage>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "conversation_id = ?", arrayOf(conversationId))
            records.forEach { record ->
                val values = ContentValues().apply {
                    put("conversation_id", conversationId)
                    put("role", record.role)
                    put("content", record.content)
                    if (record.created_at.isNotBlank()) put("created_at", record.created_at)
                }
                db.insertOrThrow("messages", null, values)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun addMessage(conversationId: String, role: String, content: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("conversation_id", conversationId)
            put("role", role)
            put("content", content)
        }
        db.insertOrThrow("messages", null, values)
        db.execSQL(
            """
            UPDATE conversations
            SET title = CASE
                    WHEN title = 'Новый диалог' AND ? = 'user' THEN substr(?, 1, 80)
                    ELSE title
                END,
                updated_at = CURRENT_TIMESTAMP
            WHERE id = ?
            """.trimIndent(),
            arrayOf(role, content, conversationId)
        )
    }

    fun deleteConversation(conversationId: String) {
        writableDatabase.delete("conversations", "id = ?", arrayOf(conversationId))
    }

    private fun upsertConversation(db: SQLiteDatabase, record: ConversationSummary) {
        val values = ContentValues().apply {
            put("id", record.id)
            put("title", record.title)
            put("created_at", record.created_at)
            put("updated_at", record.updated_at)
        }
        if (db.update("conversations", values, "id = ?", arrayOf(record.id)) == 0) {
            db.insertOrThrow("conversations", null, values)
        }
    }

    private companion object {
        const val DATABASE_NAME = "kapri_conversations.db"
        const val DATABASE_VERSION = 1
    }
}
