package com.akhm.app.data.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.Conversation
import com.akhm.app.data.models.LocalModel
import java.io.File

data class DownloadJobRecord(
    val id: String,
    val repoId: String,
    val revision: String,
    val remotePath: String,
    val fileName: String,
    val modelType: String, // "GGUF" or "MMPROJ"
    val expectedSize: Long,
    val expectedSha256: String,
    val downloadedBytes: Long,
    val status: String, // "QUEUED", "RUNNING", "PAUSED", "VERIFYING", "COMPLETED", "FAILED", "CANCELLED"
    val errorMessage: String = "",
    val partPath: String,
    val destPath: String,
    val groupId: String = "",
    val updatedAt: Long = System.currentTimeMillis()
)

class AkhmDb(context: Context) : SQLiteOpenHelper(context.applicationContext, "akhm_v2.db", null, 4) {
    private val appFilesDir: File = context.applicationContext.filesDir

    companion object {
        @Volatile private var instance: AkhmDb? = null

        fun getInstance(context: Context): AkhmDb {
            return instance ?: synchronized(this) {
                instance ?: AkhmDb(context.applicationContext).also { instance = it }
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        db.enableWriteAheadLogging()
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation_id INTEGER NOT NULL,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                thinking TEXT NOT NULL DEFAULT '',
                tps REAL NOT NULL DEFAULT 0,
                attachments_summary TEXT NOT NULL DEFAULT '',
                llm_prompt TEXT NOT NULL DEFAULT '',
                image_paths TEXT NOT NULL DEFAULT '',
                timestamp INTEGER NOT NULL
            )
        """)
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)")
        db.execSQL("""
            CREATE TABLE models (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                path TEXT NOT NULL UNIQUE,
                type TEXT NOT NULL,
                size_bytes INTEGER NOT NULL,
                mmproj_path TEXT NOT NULL DEFAULT '',
                repo_id TEXT NOT NULL DEFAULT '',
                sha256 TEXT NOT NULL DEFAULT ''
            )
        """)
        createDownloadJobsTable(db)
    }

    private fun createDownloadJobsTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS download_jobs (
                id TEXT PRIMARY KEY,
                repo_id TEXT NOT NULL,
                revision TEXT NOT NULL,
                remote_path TEXT NOT NULL,
                file_name TEXT NOT NULL,
                model_type TEXT NOT NULL,
                expected_size INTEGER NOT NULL,
                expected_sha256 TEXT NOT NULL DEFAULT '',
                downloaded_bytes INTEGER NOT NULL DEFAULT 0,
                status TEXT NOT NULL,
                error_message TEXT NOT NULL DEFAULT '',
                part_path TEXT NOT NULL,
                dest_path TEXT NOT NULL,
                group_id TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val cols = tableColumns(db, "messages")
            if ("llm_prompt" !in cols) {
                db.execSQL("ALTER TABLE messages ADD COLUMN llm_prompt TEXT NOT NULL DEFAULT ''")
            }
            if ("image_paths" !in cols) {
                db.execSQL("ALTER TABLE messages ADD COLUMN image_paths TEXT NOT NULL DEFAULT ''")
            }
        }
        if (oldVersion < 3) {
            db.execSQL("DROP TABLE IF EXISTS sd_gallery")
            db.execSQL("DELETE FROM models WHERE type LIKE 'SD_%'")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)")
        }
        if (oldVersion < 4) {
            val modelCols = tableColumns(db, "models")
            if ("repo_id" !in modelCols) {
                db.execSQL("ALTER TABLE models ADD COLUMN repo_id TEXT NOT NULL DEFAULT ''")
            }
            if ("sha256" !in modelCols) {
                db.execSQL("ALTER TABLE models ADD COLUMN sha256 TEXT NOT NULL DEFAULT ''")
            }
            createDownloadJobsTable(db)
        }
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        return cols
    }

    fun hasAnyMessage(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM messages LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun hasAnyModel(): Boolean {
        readableDatabase.rawQuery("SELECT 1 FROM models LIMIT 1", null).use { c ->
            return c.moveToFirst()
        }
    }

    fun createConversation(title: String = "New Chat"): Long {
        val cv = ContentValues().apply {
            put("title", title)
            put("updated_at", System.currentTimeMillis())
        }
        return writableDatabase.insert("conversations", null, cv)
    }

    fun listConversations(): List<Conversation> {
        val out = mutableListOf<Conversation>()
        readableDatabase.rawQuery("SELECT id, title, updated_at FROM conversations ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                out.add(Conversation(c.getLong(0), c.getString(1), c.getLong(2)))
            }
        }
        return out
    }

    fun updateConversationTitle(id: Long, title: String) {
        val cv = ContentValues().apply {
            put("title", title.take(60))
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.update("conversations", cv, "id = ?", arrayOf(id.toString()))
    }

    fun deleteConversation(id: Long) {
        val candidatePaths = collectImagePathsForQuery(
            "SELECT image_paths FROM messages WHERE conversation_id = ? AND image_paths != ''",
            arrayOf(id.toString())
        )
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.delete("messages", "conversation_id = ?", arrayOf(id.toString()))
            db.delete("conversations", "id = ?", arrayOf(id.toString()))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        deleteUnreferencedAttachments(candidatePaths)
    }

    fun insertMessage(msg: ChatMessage): Long {
        val cv = ContentValues().apply {
            put("conversation_id", msg.conversationId)
            put("role", msg.role)
            put("content", msg.content)
            put("thinking", msg.thinking)
            put("tps", msg.tps)
            put("attachments_summary", msg.attachmentsSummary)
            put("llm_prompt", msg.llmPrompt)
            put("image_paths", msg.imagePaths.joinToString("\n"))
            put("timestamp", msg.timestamp)
        }
        val db = writableDatabase
        db.beginTransaction()
        return try {
            val id = db.insert("messages", null, cv)
            val upd = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
            db.update("conversations", upd, "id = ?", arrayOf(msg.conversationId.toString()))
            db.setTransactionSuccessful()
            id
        } finally {
            db.endTransaction()
        }
    }

    fun listMessages(conversationId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, conversation_id, role, content, thinking, tps, attachments_summary, llm_prompt, image_paths, timestamp FROM messages WHERE conversation_id = ? ORDER BY id ASC",
            arrayOf(conversationId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rawImgs = c.getString(8) ?: ""
                val imgs = if (rawImgs.isEmpty()) emptyList() else rawImgs.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        conversationId = c.getLong(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        thinking = c.getString(4),
                        tps = c.getFloat(5),
                        attachmentsSummary = c.getString(6),
                        llmPrompt = c.getString(7),
                        imagePaths = imgs,
                        timestamp = c.getLong(9)
                    )
                )
            }
        }
        return out
    }

    fun deleteMessagesFrom(conversationId: Long, fromMessageId: Long, keepPaths: Set<String> = emptySet()) {
        val candidatePaths = collectImagePathsForQuery(
            "SELECT image_paths FROM messages WHERE conversation_id = ? AND id >= ? AND image_paths != ''",
            arrayOf(conversationId.toString(), fromMessageId.toString())
        ) - keepPaths
        writableDatabase.delete(
            "messages",
            "conversation_id = ? AND id >= ?",
            arrayOf(conversationId.toString(), fromMessageId.toString())
        )
        deleteUnreferencedAttachments(candidatePaths)
    }

    private fun collectImagePathsForQuery(sql: String, args: Array<String>): Set<String> {
        val out = mutableSetOf<String>()
        readableDatabase.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0) ?: ""
                raw.split('\n').map { it.trim() }.filter { it.isNotEmpty() }.forEach { out.add(it) }
            }
        }
        return out
    }

    /**
     * D9: Safely delete attachment image files under app filesDir/attachments that are no longer
     * referenced by any remaining message in the database.
     */
    fun deleteUnreferencedAttachments(candidatePaths: Set<String>) {
        if (candidatePaths.isEmpty()) return
        val stillReferenced = collectImagePathsForQuery(
            "SELECT image_paths FROM messages WHERE image_paths != ''",
            emptyArray()
        )
        val attDirCanonical = runCatching { File(appFilesDir, "attachments").canonicalPath }.getOrNull() ?: return
        for (path in candidatePaths) {
            if (path in stillReferenced) continue
            runCatching {
                val f = File(path)
                val canonical = f.canonicalPath
                if (canonical.startsWith(attDirCanonical + File.separator) && f.exists()) {
                    f.delete()
                }
            }
        }
    }

    fun upsertModel(model: LocalModel): Long {
        val cv = ContentValues().apply {
            put("name", model.name)
            put("path", model.path)
            put("type", model.type)
            put("size_bytes", model.sizeBytes)
            put("mmproj_path", model.mmprojPath)
            put("repo_id", model.repoId)
            put("sha256", model.sha256)
        }
        return writableDatabase.insertWithOnConflict("models", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateModelMmproj(modelId: Long, mmprojPath: String) {
        val cv = ContentValues().apply { put("mmproj_path", mmprojPath) }
        writableDatabase.update("models", cv, "id = ?", arrayOf(modelId.toString()))
    }

    fun renameModel(modelId: Long, newName: String) {
        val trimmed = newName.trim().take(120)
        if (trimmed.isEmpty()) return
        val cv = ContentValues().apply { put("name", trimmed) }
        writableDatabase.update("models", cv, "id = ?", arrayOf(modelId.toString()))
    }

    fun listModels(): List<LocalModel> {
        val out = mutableListOf<LocalModel>()
        readableDatabase.rawQuery(
            "SELECT id, name, path, type, size_bytes, mmproj_path, repo_id, sha256 FROM models WHERE type IN ('GGUF', 'MMPROJ') ORDER BY id DESC",
            null
        ).use { c ->
            while (c.moveToNext()) {
                val p = c.getString(2)
                if (File(p).exists()) {
                    out.add(
                        LocalModel(
                            id = c.getLong(0),
                            name = c.getString(1),
                            path = p,
                            type = c.getString(3),
                            sizeBytes = c.getLong(4),
                            mmprojPath = c.getString(5),
                            repoId = c.getString(6) ?: "",
                            sha256 = c.getString(7) ?: ""
                        )
                    )
                }
            }
        }
        return out
    }

    fun deleteModel(model: LocalModel) {
        val modelsDirCanonical = runCatching { File(appFilesDir, "models").canonicalPath }.getOrNull()
        runCatching {
            val f = File(model.path)
            val canonical = f.canonicalPath
            if (modelsDirCanonical != null && canonical.startsWith(modelsDirCanonical + File.separator) && f.exists()) {
                f.delete()
            }
        }
        // Clear any GGUF references to a deleted mmproj
        if (model.type == "MMPROJ") {
            val cv = ContentValues().apply { put("mmproj_path", "") }
            writableDatabase.update("models", cv, "mmproj_path = ?", arrayOf(model.path))
        }
        writableDatabase.delete("models", "id = ?", arrayOf(model.id.toString()))
    }

    fun upsertDownloadJob(job: DownloadJobRecord) {
        val cv = ContentValues().apply {
            put("id", job.id)
            put("repo_id", job.repoId)
            put("revision", job.revision)
            put("remote_path", job.remotePath)
            put("file_name", job.fileName)
            put("model_type", job.modelType)
            put("expected_size", job.expectedSize)
            put("expected_sha256", job.expectedSha256)
            put("downloaded_bytes", job.downloadedBytes)
            put("status", job.status)
            put("error_message", job.errorMessage)
            put("part_path", job.partPath)
            put("dest_path", job.destPath)
            put("group_id", job.groupId)
            put("updated_at", job.updatedAt)
        }
        writableDatabase.insertWithOnConflict("download_jobs", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun listDownloadJobs(): List<DownloadJobRecord> {
        val out = mutableListOf<DownloadJobRecord>()
        readableDatabase.rawQuery("SELECT id, repo_id, revision, remote_path, file_name, model_type, expected_size, expected_sha256, downloaded_bytes, status, error_message, part_path, dest_path, group_id, updated_at FROM download_jobs ORDER BY updated_at DESC", null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    DownloadJobRecord(
                        id = c.getString(0),
                        repoId = c.getString(1),
                        revision = c.getString(2),
                        remotePath = c.getString(3),
                        fileName = c.getString(4),
                        modelType = c.getString(5),
                        expectedSize = c.getLong(6),
                        expectedSha256 = c.getString(7) ?: "",
                        downloadedBytes = c.getLong(8),
                        status = c.getString(9),
                        errorMessage = c.getString(10) ?: "",
                        partPath = c.getString(11),
                        destPath = c.getString(12),
                        groupId = c.getString(13) ?: "",
                        updatedAt = c.getLong(14)
                    )
                )
            }
        }
        return out
    }

    fun deleteDownloadJob(id: String) {
        writableDatabase.delete("download_jobs", "id = ?", arrayOf(id))
    }
}
