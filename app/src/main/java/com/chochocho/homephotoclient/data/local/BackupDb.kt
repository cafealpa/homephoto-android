package com.chochocho.homephotoclient.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class LocalAsset(
    val uri: String,
    val displayName: String,
    val size: Long,
    val mtime: Long?,
    val hash: String?,
    val status: String,       // NEW | HASHED | SERVER_QUEUED | UPLOADED | FAILED | SKIPPED | RESTORE
    val error: String?,
    val modifiedAt: Long? = null,
    val mediaGeneration: Long? = null,
)

/** 백업 실패 이력 한 건. 어떤 파일이 어느 단계에서 왜 실패했는지 남긴다. */
data class FailureEntry(
    val id: Long,
    val at: Long,             // epoch millis
    val displayName: String,
    val stage: String,        // 해시 | 업로드 | 실행
    val message: String,
)

/**
 * 업로드 상태 추적용 로컬 DB.
 * Room 대신 직접 구현 — 테이블 하나에 코드 생성기(KSP) 의존을 더할 이유가 없다.
 */
class BackupDb(context: Context, name: String = "backup.db") : SQLiteOpenHelper(context, name, null, 4) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE local_assets (
              uri          TEXT PRIMARY KEY,
              display_name TEXT NOT NULL,
              size         INTEGER NOT NULL,
              mtime        INTEGER,
              modified_at  INTEGER,
              media_generation INTEGER,
              needs_hash   INTEGER NOT NULL DEFAULT 0,
              in_scope     INTEGER NOT NULL DEFAULT 1,
              hash         TEXT,
              status       TEXT NOT NULL DEFAULT 'NEW',
              error        TEXT
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_local_assets_status ON local_assets(status)")
        db.execSQL("CREATE INDEX idx_local_assets_hash ON local_assets(hash)")
        createFailureLog(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) createFailureLog(db)
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE local_assets ADD COLUMN modified_at INTEGER")
            // 기존 행은 변경 번호가 없는 미디어도 다음 스캔에서 한 번 검증한다.
            db.execSQL("ALTER TABLE local_assets ADD COLUMN media_generation INTEGER DEFAULT -1")
            db.execSQL("ALTER TABLE local_assets ADD COLUMN needs_hash INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 4) db.execSQL("ALTER TABLE local_assets ADD COLUMN in_scope INTEGER NOT NULL DEFAULT 1")
    }

    private fun createFailureLog(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS failure_log (
              id           INTEGER PRIMARY KEY AUTOINCREMENT,
              at           INTEGER NOT NULL,
              display_name TEXT NOT NULL,
              stage        TEXT NOT NULL,
              message      TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    // ---- 실패 이력 ----

    /** 실패 한 건 기록. 오래된 것은 최근 [MAX_FAILURE_LOG]건만 남기고 정리한다. */
    fun logFailure(displayName: String, stage: String, message: String) {
        val db = writableDatabase
        db.execSQL(
            "INSERT INTO failure_log (at, display_name, stage, message) VALUES (?, ?, ?, ?)",
            arrayOf(System.currentTimeMillis(), displayName, stage, message.take(500)),
        )
        db.execSQL(
            "DELETE FROM failure_log WHERE id NOT IN (SELECT id FROM failure_log ORDER BY id DESC LIMIT $MAX_FAILURE_LOG)"
        )
    }

    /** 최근 실패 이력 (최신순) */
    fun failureLog(limit: Int = MAX_FAILURE_LOG): List<FailureEntry> =
        readableDatabase.rawQuery(
            "SELECT id, at, display_name, stage, message FROM failure_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        FailureEntry(
                            id = cursor.getLong(0),
                            at = cursor.getLong(1),
                            displayName = cursor.getString(2),
                            stage = cursor.getString(3),
                            message = cursor.getString(4),
                        )
                    )
                }
            }
        }

    fun failureLogCount(): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM failure_log", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    fun clearFailureLog() {
        writableDatabase.execSQL("DELETE FROM failure_log")
    }

    // ---- 자산 상태 ----

    /** MediaStore에서 이번에 읽을 수 있는 DCIM 목록. 범위를 벗어난 URI의 백업 이력은 보존한다. */
    fun upsertScanned(items: List<LocalAsset>) {
        val visible = items.mapTo(HashSet()) { it.uri }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val hidden = db.rawQuery("SELECT uri FROM local_assets WHERE in_scope=1", null).use { rows ->
                buildList {
                    while (rows.moveToNext()) {
                        val uri = rows.getString(0)
                        if (uri !in visible) add(uri)
                    }
                }
            }
            for (chunk in hidden.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL("UPDATE local_assets SET in_scope=0 WHERE uri IN ($placeholders)", chunk.toTypedArray())
            }
            for (item in items) {
                db.execSQL("""
                    INSERT INTO local_assets(uri,display_name,size,mtime,modified_at,media_generation)
                    VALUES(?,?,?,?,?,?)
                    ON CONFLICT(uri) DO UPDATE SET in_scope=1, display_name=excluded.display_name, size=excluded.size,
                        mtime=excluded.mtime, modified_at=excluded.modified_at, media_generation=excluded.media_generation,
                        needs_hash=(needs_hash OR size!=excluded.size OR modified_at IS NOT excluded.modified_at
                            OR media_generation IS NOT excluded.media_generation)
                    WHERE in_scope=0 OR display_name!=excluded.display_name OR size!=excluded.size OR mtime IS NOT excluded.mtime
                        OR modified_at IS NOT excluded.modified_at OR media_generation IS NOT excluded.media_generation
                """.trimIndent(), arrayOf<Any?>(item.uri, item.displayName, item.size, item.mtime, item.modifiedAt, item.mediaGeneration))
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun itemsToHash(): List<LocalAsset> =
        items("needs_hash=1 OR status='NEW' OR (status='FAILED' AND hash IS NULL)", emptyArray())

    fun itemsWithStatus(vararg statuses: String): List<LocalAsset> {
        val placeholders = statuses.joinToString(",") { "?" }
        return items("needs_hash=0 AND status IN ($placeholders)", statuses)
    }

    fun pendingByHashForServerCheck(): Map<String, Boolean> = readableDatabase.rawQuery(
        """SELECT hash, MAX(status IN ('HASHED','FAILED')) FROM local_assets
            WHERE in_scope=1 AND needs_hash=0 AND hash IS NOT NULL
            AND status IN ('HASHED','FAILED','UPLOADED','SKIPPED','SERVER_QUEUED') GROUP BY hash""", null,
    ).use { cursor ->
        buildMap {
            while (cursor.moveToNext()) put(cursor.getString(0), cursor.getInt(1) != 0)
        }
    }

    fun uploadGroups(): List<List<LocalAsset>> = itemsWithStatus("HASHED", "FAILED", "RESTORE")
        .filter { it.hash != null }.groupBy { it.hash!! }.values.toList()

    private fun items(where: String, args: Array<out String>): List<LocalAsset> =
        readableDatabase.rawQuery(
            "SELECT uri, display_name, size, mtime, hash, status, error, modified_at, media_generation FROM local_assets WHERE in_scope=1 AND ($where) ORDER BY mtime DESC",
            args,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(
                        LocalAsset(
                            uri = cursor.getString(0),
                            displayName = cursor.getString(1),
                            size = cursor.getLong(2),
                            mtime = if (cursor.isNull(3)) null else cursor.getLong(3),
                            hash = cursor.getString(4),
                            status = cursor.getString(5),
                            error = cursor.getString(6),
                            modifiedAt = if (cursor.isNull(7)) null else cursor.getLong(7),
                            mediaGeneration = if (cursor.isNull(8)) null else cursor.getLong(8),
                        )
                    )
                }
            }
        }

    fun updateHash(uri: String, hash: String) {
        writableDatabase.execSQL(
            """UPDATE local_assets SET status=CASE
                WHEN hash=? AND status IN ('UPLOADED','SERVER_QUEUED','SKIPPED','RESTORE') THEN status ELSE 'HASHED' END,
                hash=?, needs_hash=0, error=NULL WHERE uri=?""",
            arrayOf(hash, hash, uri),
        )
    }

    fun updateStatus(uri: String, status: String, error: String? = null) {
        writableDatabase.execSQL(
            "UPDATE local_assets SET status = ?, error = ? WHERE uri = ?",
            arrayOf(status, error, uri),
        )
    }

    fun requireRehash(uri: String, reason: String) {
        writableDatabase.execSQL(
            """UPDATE local_assets SET needs_hash=1, error=?,
                status=CASE WHEN status IN ('RESTORE','SKIPPED') THEN status ELSE 'FAILED' END WHERE uri=?""",
            arrayOf(reason, uri),
        )
    }

    /**
     * 서버에서 삭제된 해시들을 SKIPPED로 마킹 — 재백업 때 올리지 않는다.
     * 단, 사용자가 명시적으로 재업로드를 지정한 RESTORE 상태는 건드리지 않는다.
     */
    fun markSkippedByHashes(hashes: Collection<String>) {
        if (hashes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in hashes.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "UPDATE local_assets SET status = 'SKIPPED', error = NULL WHERE in_scope=1 AND needs_hash=0 AND hash IN ($placeholders) AND status NOT IN ('RESTORE','SKIPPED')",
                    chunk.toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 스킵된 항목을 사용자가 선택해 다시 올리기로 함 → RESTORE 상태 (스킵 마킹을 우회하고 업로드됨) */
    fun requeueByUris(uris: Collection<String>) {
        if (uris.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in uris.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "UPDATE local_assets SET status = 'RESTORE', error = NULL WHERE in_scope=1 AND uri IN ($placeholders)",
                    chunk.toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 서버에서 사라진 해시들을 재업로드 대기(HASHED)로 되돌림 — 서버 데이터 유실 시 자기치유용 */
    fun revertToHashedByHashes(hashes: Collection<String>) {
        if (hashes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in hashes.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "UPDATE local_assets SET status = 'HASHED', error = NULL WHERE in_scope=1 AND needs_hash=0 AND status IN ('UPLOADED', 'SERVER_QUEUED') AND hash IN ($placeholders)",
                    chunk.toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** 서버에 이미 있는 해시들을 UPLOADED로 마킹 */
    fun markUploadedByHashes(hashes: Collection<String>, status: String = "UPLOADED") {
        if (hashes.isEmpty()) return
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (chunk in hashes.chunked(500)) {
                val placeholders = chunk.joinToString(",") { "?" }
                db.execSQL(
                    "UPDATE local_assets SET status = ?, error = NULL WHERE in_scope=1 AND needs_hash=0 AND (status != ? OR error IS NOT NULL) AND hash IN ($placeholders)",
                    (listOf(status, status) + chunk).toTypedArray(),
                )
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    companion object {
        /** 실패 이력 보관 상한 — 넘으면 오래된 것부터 지운다 */
        const val MAX_FAILURE_LOG = 500
    }

    fun counts(): Map<String, Int> =
        readableDatabase.rawQuery(
            """SELECT CASE WHEN needs_hash=1 AND status IN ('UPLOADED','SERVER_QUEUED') THEN 'NEW'
                ELSE status END AS shown_status, COUNT(*) FROM local_assets WHERE in_scope=1 GROUP BY shown_status""", null,
        ).use { cursor ->
            buildMap {
                while (cursor.moveToNext()) put(cursor.getString(0), cursor.getInt(1))
            }
        }
}
