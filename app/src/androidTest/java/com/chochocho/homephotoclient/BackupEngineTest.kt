package com.chochocho.homephotoclient

import android.Manifest
import android.content.ContentProvider
import android.content.ContentResolver
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.chochocho.homephotoclient.backup.BackupEngine
import com.chochocho.homephotoclient.backup.BackupState
import com.chochocho.homephotoclient.data.MediaAccess
import com.chochocho.homephotoclient.data.SettingsRepository
import com.chochocho.homephotoclient.data.local.BackupDb
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileNotFoundException
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class BackupEngineTest {
    @Test fun selectedUnreadablePhotoCountsAsFailureAndDeniedAccessStopsBeforeScanning() = runBlocking {
        assumeTrue(Build.VERSION.SDK_INT >= 34)
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val grants = mutableSetOf(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED, Manifest.permission.ACCESS_MEDIA_LOCATION)
        var queries = 0
        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                               selectionArgs: Array<out String>?, sortOrder: String?) = MatrixCursor(projection!!).apply {
                queries++
                if (uri == MediaStore.Images.Media.EXTERNAL_CONTENT_URI) {
                    addRow(arrayOf<Any>(1L, "unreadable.jpg", 12L, 1000L, 2L, 3L))
                }
            }
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor = throw FileNotFoundException("unreadable")
            override fun getType(uri: Uri) = "image/jpeg"
            override fun insert(uri: Uri, values: ContentValues?): Uri? = error("unexpected insert")
            override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = error("unexpected update")
            override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = error("unexpected delete")
        }
        val resolver = ContentResolver.wrap(provider)
        val context = object : ContextWrapper(target) {
            override fun getContentResolver() = resolver
            override fun checkSelfPermission(permission: String) =
                if (permission in grants) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val name = "backup-engine-test-${UUID.randomUUID()}.db"
        try {
            BackupDb(target, name).use { db ->
                val engine = BackupEngine(context, SettingsRepository(target), db)
                assertFalse(MediaAccess.current(context).full)
                val result = engine.runBackupOnce()
                assertTrue("$result, failures=${db.failureLog()}", result is BackupState.Done)
                val done = result as BackupState.Done
                assertEquals(1, done.failed)
                assertEquals(0, done.uploaded)
                assertEquals("해시", db.failureLog().single().stage)
                assertEquals(2, queries)
                grants.clear()
                val denied = engine.runBackupOnce() as BackupState.Error
                assertFalse(denied.retryable)
                assertEquals(2, queries)
            }
        } finally {
            target.deleteDatabase(name)
        }
        Unit
    }
}
