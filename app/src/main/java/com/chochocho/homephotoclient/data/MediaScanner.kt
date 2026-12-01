package com.chochocho.homephotoclient.data

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import com.chochocho.homephotoclient.data.local.LocalAsset
import java.io.IOException

internal data class MediaAccess(val allImages: Boolean, val allVideos: Boolean, val selected: Boolean, val location: Boolean) {
    val full get() = allImages && allVideos
    val readable get() = allImages || allVideos || selected

    val permissionMessage: String? get() = when {
        !readable -> "백업할 사진과 동영상의 읽기 권한이 필요합니다."
        !location -> "사진의 원본 위치 정보를 보존하려면 미디어 위치 권한이 필요합니다."
        else -> null
    }

    companion object {
        fun current(context: Context): MediaAccess {
            fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
            val location = granted(Manifest.permission.ACCESS_MEDIA_LOCATION)
            if (Build.VERSION.SDK_INT < 33) {
                val storage = granted(Manifest.permission.READ_EXTERNAL_STORAGE)
                return MediaAccess(storage, storage, false, location)
            }
            return MediaAccess(granted(Manifest.permission.READ_MEDIA_IMAGES), granted(Manifest.permission.READ_MEDIA_VIDEO),
                Build.VERSION.SDK_INT >= 34 && granted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED), location)
        }
    }
}

/** MediaStore에서 백업 대상 파일을 나열한다. 기본 범위: DCIM (카메라 사진·동영상). */
object MediaScanner {

    internal fun scanDcim(context: Context, access: MediaAccess): List<LocalAsset> = buildList {
        if (access.allImages || access.selected) addAll(scan(context, MediaStore.Images.Media.EXTERNAL_CONTENT_URI))
        if (access.allVideos || access.selected) addAll(scan(context, MediaStore.Video.Media.EXTERNAL_CONTENT_URI))
    }

    private fun scan(context: Context, collection: Uri): List<LocalAsset> {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_TAKEN,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.GENERATION_MODIFIED,
        )
        val cursor = context.contentResolver.query(
            collection,
            projection,
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
            arrayOf("DCIM/%"),
            null,
        ) ?: throw IOException("DCIM 미디어 목록을 읽을 수 없습니다.")

        return cursor.use {
            val idCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val takenCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_TAKEN)
            val modifiedCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
            val generationCol = it.getColumnIndexOrThrow(MediaStore.MediaColumns.GENERATION_MODIFIED)
            buildList {
                while (it.moveToNext()) {
                    val name = it.getString(nameCol) ?: continue
                    val size = it.getLong(sizeCol)
                    if (size <= 0) continue
                    // 촬영시각(ms) 우선, 없으면 파일 수정시각(s → ms)
                    val modifiedAt = if (it.isNull(modifiedCol)) null else it.getLong(modifiedCol) * 1000
                    val mtime = when {
                        !it.isNull(takenCol) && it.getLong(takenCol) > 0 -> it.getLong(takenCol)
                        else -> modifiedAt?.takeIf { value -> value > 0 }
                    }
                    add(
                        LocalAsset(
                            uri = ContentUris.withAppendedId(collection, it.getLong(idCol)).toString(),
                            displayName = name,
                            size = size,
                            mtime = mtime,
                            modifiedAt = modifiedAt,
                            mediaGeneration = if (it.isNull(generationCol)) null else it.getLong(generationCol),
                            hash = null,
                            status = "NEW",
                            error = null,
                        )
                    )
                }
            }
        }
    }
}
