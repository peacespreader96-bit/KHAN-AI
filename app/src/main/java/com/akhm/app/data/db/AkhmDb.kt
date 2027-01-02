package com.akhm.app.data.db

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.akhm.app.data.models.ChatMessage
import com.akhm.app.data.models.Conversation
import com.akhm.app.data.models.LocalModel
import java.io.File

class AkhmDb(context: Context) : SQLiteOpenHelper(context, "akhm_v2.db", null, 5) {
    private val appFilesDir: File = context.applicationContext.filesDir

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
                model_label TEXT NOT NULL DEFAULT '',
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
                fingerprint TEXT NOT NULL DEFAULT '',
                architecture TEXT NOT NULL DEFAULT '',
                ctx_limit INTEGER NOT NULL DEFAULT 4096,
                diffusion_profile TEXT NOT NULL DEFAULT '',
                bundle_dir TEXT NOT NULL DEFAULT '',
                vae_path TEXT NOT NULL DEFAULT '',
                taesd_path TEXT NOT NULL DEFAULT '',
                clip_l_path TEXT NOT NULL DEFAULT '',
                clip_g_path TEXT NOT NULL DEFAULT '',
                t5xxl_path TEXT NOT NULL DEFAULT ''
            )
        """)
        createModelTuningTable(db)
    }

    private fun createModelTuningTable(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS model_tuning (
                fingerprint TEXT PRIMARY KEY,
                kind TEXT NOT NULL,
                config_json TEXT NOT NULL,
                updated_at INTEGER NOT NULL
            )
        """)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            val cols = tableColumns(db, "messages")
            if ("llm_prompt" !in cols) db.execSQL("ALTER TABLE messages ADD COLUMN llm_prompt TEXT NOT NULL DEFAULT ''")
            if ("image_paths" !in cols) db.execSQL("ALTER TABLE messages ADD COLUMN image_paths TEXT NOT NULL DEFAULT ''")
        }
        if (oldVersion < 3) {
            db.execSQL("DROP TABLE IF EXISTS sd_gallery")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id)")
        }
        if (oldVersion < 5) {
            db.execSQL("DROP TABLE IF EXISTS download_jobs")
            val msgCols = tableColumns(db, "messages")
            if ("model_label" !in msgCols) {
                db.execSQL("ALTER TABLE messages ADD COLUMN model_label TEXT NOT NULL DEFAULT ''")
            }
            val modelCols = tableColumns(db, "models")
            val addCols = listOf(
                "fingerprint" to "TEXT NOT NULL DEFAULT ''",
                "architecture" to "TEXT NOT NULL DEFAULT ''",
                "ctx_limit" to "INTEGER NOT NULL DEFAULT 4096",
                "diffusion_profile" to "TEXT NOT NULL DEFAULT ''",
                "bundle_dir" to "TEXT NOT NULL DEFAULT ''",
                "vae_path" to "TEXT NOT NULL DEFAULT ''",
                "taesd_path" to "TEXT NOT NULL DEFAULT ''",
                "clip_l_path" to "TEXT NOT NULL DEFAULT ''",
                "clip_g_path" to "TEXT NOT NULL DEFAULT ''",
                "t5xxl_path" to "TEXT NOT NULL DEFAULT ''"
            )
            for ((col, def) in addCols) {
                if (col !in modelCols) {
                    db.execSQL("ALTER TABLE models ADD COLUMN $col $def")
                }
            }
            createModelTuningTable(db)
        }
    }

    private fun tableColumns(db: SQLiteDatabase, table: String): Set<String> {
        val cols = mutableSetOf<String>()
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            while (c.moveToNext()) cols.add(c.getString(1))
        }
        return cols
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
        writableDatabase.delete("messages", "conversation_id = ?", arrayOf(id.toString()))
        writableDatabase.delete("conversations", "id = ?", arrayOf(id.toString()))
        deleteUnreferencedAttachments(candidatePaths)
    }

    fun insertMessage(msg: ChatMessage): Long {
        val cv = ContentValues().apply {
            put("conversation_id", msg.conversationId)
            put("role", msg.role)
            put("content", msg.content)
            put("thinking", msg.thinking)
            put("tps", msg.tps)
            put("model_label", msg.modelLabel)
            put("attachments_summary", msg.attachmentsSummary)
            put("llm_prompt", msg.llmPrompt)
            put("image_paths", msg.imagePaths.joinToString("\n"))
            put("timestamp", msg.timestamp)
        }
        val id = writableDatabase.insert("messages", null, cv)
        val upd = ContentValues().apply { put("updated_at", System.currentTimeMillis()) }
        writableDatabase.update("conversations", upd, "id = ?", arrayOf(msg.conversationId.toString()))
        return id
    }

    fun listMessages(conversationId: Long): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        readableDatabase.rawQuery(
            "SELECT id, conversation_id, role, content, thinking, tps, model_label, attachments_summary, llm_prompt, image_paths, timestamp FROM messages WHERE conversation_id = ? ORDER BY id ASC",
            arrayOf(conversationId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val rawImgs = c.getString(9) ?: ""
                val imgs = if (rawImgs.isEmpty()) emptyList() else rawImgs.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
                out.add(
                    ChatMessage(
                        id = c.getLong(0),
                        conversationId = c.getLong(1),
                        role = c.getString(2),
                        content = c.getString(3),
                        thinking = c.getString(4),
                        tps = c.getFloat(5),
                        modelLabel = c.getString(6) ?: "",
                        attachmentsSummary = c.getString(7),
                        llmPrompt = c.getString(8),
                        imagePaths = imgs,
                        timestamp = c.getLong(10)
                    )
                )
            }
        }
        return out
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

    fun deleteUnreferencedAttachments(candidatePaths: Set<String>) {
        if (candidatePaths.isEmpty()) return
        val stillReferenced = collectImagePathsForQuery(
            "SELECT image_paths FROM messages WHERE image_paths != ''",
            emptyArray()
        )
        val attDir = runCatching { File(appFilesDir, "attachments").canonicalPath }.getOrNull()
        val genDir = runCatching { File(appFilesDir, "generated").canonicalPath }.getOrNull()
        for (path in candidatePaths) {
            if (path in stillReferenced) continue
            runCatching {
                val f = File(path)
                val canonical = f.canonicalPath
                val inSafeDir = (attDir != null && canonical.startsWith(attDir + File.separator)) ||
                    (genDir != null && canonical.startsWith(genDir + File.separator))
                if (inSafeDir && f.exists()) f.delete()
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
            put("fingerprint", model.fingerprint)
            put("architecture", model.architecture)
            put("ctx_limit", model.contextLimit)
            put("diffusion_profile", model.diffusionProfileJson)
            put("bundle_dir", model.bundleDir)
            put("vae_path", model.vaePath)
            put("taesd_path", model.taesdPath)
            put("clip_l_path", model.clipLPath)
            put("clip_g_path", model.clipGPath)
            put("t5xxl_path", model.t5xxlPath)
        }
        return writableDatabase.insertWithOnConflict("models", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun updateModelMmproj(modelId: Long, mmprojPath: String) {
        val cv = ContentValues().apply { put("mmproj_path", mmprojPath) }
        writableDatabase.update("models", cv, "id = ?", arrayOf(modelId.toString()))
    }

    fun updateDiffusionProfile(modelId: Long, profileJson: String) {
        val cv = ContentValues().apply { put("diffusion_profile", profileJson) }
        writableDatabase.update("models", cv, "id = ?", arrayOf(modelId.toString()))
    }

    fun listModels(): List<LocalModel> {
        val out = mutableListOf<LocalModel>()
        readableDatabase.rawQuery(
            """SELECT id, name, path, type, size_bytes, mmproj_path, fingerprint, architecture,
                      ctx_limit, diffusion_profile, bundle_dir, vae_path, taesd_path,
                      clip_l_path, clip_g_path, t5xxl_path
               FROM models WHERE type IN ('GGUF', 'MMPROJ', 'DIFFUSION') ORDER BY id DESC""",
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
                            mmprojPath = c.getString(5) ?: "",
                            fingerprint = c.getString(6) ?: "",
                            architecture = c.getString(7) ?: "",
                            contextLimit = c.getInt(8),
                            diffusionProfileJson = c.getString(9) ?: "",
                            bundleDir = c.getString(10) ?: "",
                            vaePath = c.getString(11) ?: "",
                            taesdPath = c.getString(12) ?: "",
                            clipLPath = c.getString(13) ?: "",
                            clipGPath = c.getString(14) ?: "",
                            t5xxlPath = c.getString(15) ?: ""
                        )
                    )
                }
            }
        }
        return out
    }

    fun deleteModel(model: LocalModel) {
        runCatching {
            if (model.bundleDir.isNotBlank()) {
                File(model.bundleDir).deleteRecursively()
            } else {
                File(model.path).delete()
            }
        }
        if (model.type == "MMPROJ") {
            val cv = ContentValues().apply { put("mmproj_path", "") }
            writableDatabase.update("models", cv, "mmproj_path = ?", arrayOf(model.path))
        }
        if (model.fingerprint.isNotBlank()) {
            writableDatabase.delete("model_tuning", "fingerprint = ?", arrayOf(model.fingerprint))
        }
        writableDatabase.delete("models", "id = ?", arrayOf(model.id.toString()))
    }

    fun saveTuningJson(fingerprint: String, kind: String, json: String) {
        if (fingerprint.isBlank()) return
        val cv = ContentValues().apply {
            put("fingerprint", fingerprint)
            put("kind", kind)
            put("config_json", json)
            put("updated_at", System.currentTimeMillis())
        }
        writableDatabase.insertWithOnConflict("model_tuning", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun loadTuningJson(fingerprint: String): String {
        if (fingerprint.isBlank()) return ""
        readableDatabase.rawQuery(
            "SELECT config_json FROM model_tuning WHERE fingerprint = ?",
            arrayOf(fingerprint)
        ).use { c ->
            return if (c.moveToFirst()) c.getString(0) ?: "" else ""
        }
    }
}
