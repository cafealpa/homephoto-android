package com.chochocho.homephotoclient

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chochocho.homephotoclient.data.local.BackupDb
import com.chochocho.homephotoclient.data.local.LocalAsset
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupDbTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "backup-test-${UUID.randomUUID()}.db"
    private val db = BackupDb(context, name)
    private val first = LocalAsset("a", "a.jpg", 100, 1000, null, "NEW", null, 2000, 10)

    @After fun close() {
        db.close()
        context.deleteDatabase(name)
    }

    @Test fun editsIncludingSameSizeAreRehashedWhileIdenticalCopiesShareAnUpload() {
        val second = first.copy(uri = "b")
        db.upsertScanned(listOf(first, second))
        db.itemsToHash().forEach { db.updateHash(it.uri, "original") }
        assertEquals(setOf("a", "b"), db.uploadGroups().single().map { it.uri }.toSet())
        assertEquals(mapOf("original" to true), db.pendingByHashForServerCheck())
        db.markUploadedByHashes(listOf("original"), "SERVER_QUEUED")
        assertEquals(mapOf("original" to false), db.pendingByHashForServerCheck())
        db.upsertScanned(listOf(first, second))
        assertTrue(db.itemsToHash().isEmpty())
        assertEquals(2, db.itemsWithStatus("SERVER_QUEUED").size)
        db.upsertScanned(listOf(first.copy(mediaGeneration = 11), second))
        assertEquals("a", db.itemsToHash().single().uri)
        assertEquals(1, db.counts()["NEW"])
        db.requireRehash("a", "temporarily unavailable")
        db.markUploadedByHashes(listOf("original"))
        assertEquals("b", db.itemsWithStatus("UPLOADED").single().uri)
        assertTrue(db.uploadGroups().isEmpty())
        db.updateHash("a", "edited")
        assertEquals("edited", db.uploadGroups().single().single().hash)
        db.upsertScanned(listOf(second.copy(size = 200)))
        assertEquals("b", db.itemsToHash().single().uri)
    }

    @Test fun partialAccessLimitsEveryBackupStageAndPreservesHiddenHistory() {
        val second = first.copy(uri = "b")
        val third = first.copy(uri = "c")
        db.upsertScanned(listOf(first, second, third))
        db.updateHash("a", "shared")
        db.updateHash("b", "shared")
        db.upsertScanned(listOf(first))
        assertTrue(db.itemsToHash().isEmpty())
        assertEquals(mapOf("shared" to true), db.pendingByHashForServerCheck())
        assertEquals(listOf("a"), db.uploadGroups().single().map { it.uri })
        db.markUploadedByHashes(listOf("shared"))
        assertEquals(mapOf("UPLOADED" to 1), db.counts())
        db.upsertScanned(emptyList())
        assertTrue(db.counts().isEmpty())
        assertTrue(db.pendingByHashForServerCheck().isEmpty())
        db.upsertScanned(listOf(first, second, third))
        assertEquals(mapOf("UPLOADED" to 1, "HASHED" to 1, "NEW" to 1), db.counts())
    }

    @Test fun v2RowsAreVerifiedAndSkippedAndRestoreIntentSurvive() {
        context.openOrCreateDatabase(name, Context.MODE_PRIVATE, null).use { old ->
            old.execSQL("""CREATE TABLE local_assets (uri TEXT PRIMARY KEY, display_name TEXT NOT NULL,
                size INTEGER NOT NULL, mtime INTEGER, hash TEXT, status TEXT NOT NULL DEFAULT 'NEW', error TEXT)""")
            old.execSQL("INSERT INTO local_assets VALUES ('a','a.jpg',100,1000,'old','SKIPPED',NULL)")
            old.execSQL("INSERT INTO local_assets VALUES ('b','b.jpg',100,1000,'old','RESTORE',NULL)")
            old.version = 2
        }
        db.upsertScanned(listOf(first.copy(modifiedAt = null, mediaGeneration = null), first.copy(uri = "b")))
        assertEquals(2, db.itemsToHash().size)
        db.itemsToHash().forEach { db.updateHash(it.uri, "old") }
        assertEquals("a", db.itemsWithStatus("SKIPPED").single().uri)
        assertEquals("b", db.itemsWithStatus("RESTORE").single().uri)
        assertEquals("b", db.uploadGroups().single().single().uri)
    }
}
