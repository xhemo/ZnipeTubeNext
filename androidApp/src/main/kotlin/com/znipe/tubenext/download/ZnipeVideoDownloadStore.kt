package com.znipe.tubenext.download

import android.content.Context
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File

@Serializable
data class ZnipeVideoMetadata(
    val songId: String,
    val fileName: String,
    val mimeType: String,
    val width: Int? = null,
    val height: Int,
    val fileSize: Long,
    val sourceVideoId: String,
)

class ZnipeVideoDownloadStore(
    context: Context,
) {
    private val videosDir = File(context.filesDir, "znipe_videos").apply { mkdirs() }
    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true }
    private val _videos = MutableStateFlow<Map<String, ZnipeVideoMetadata>>(emptyMap())
    val videos: StateFlow<Map<String, ZnipeVideoMetadata>> = _videos.asStateFlow()

    init {
        refreshFromDisk()
    }

    fun refreshFromDisk() {
        synchronized(lock) {
            val loaded = mutableMapOf<String, ZnipeVideoMetadata>()
            videosDir.listFiles { _, name -> name.endsWith(META_SUFFIX) }.orEmpty().forEach { metaFile ->
                runCatching {
                    val meta = json.decodeFromString<ZnipeVideoMetadata>(metaFile.readText())
                    val videoFile = File(videosDir, meta.fileName)
                    if (videoFile.isFile && videoFile.length() > 0L) {
                        loaded[meta.songId] = meta.copy(fileSize = videoFile.length())
                    } else {
                        metaFile.delete()
                    }
                }.onFailure { error ->
                    Timber.tag(TAG).w(error, "Failed to read video metadata %s", metaFile.name)
                }
            }
            _videos.value = loaded
        }
    }

    fun hasVideo(songId: String): Boolean = videoFile(songId) != null

    fun getMetadata(songId: String): ZnipeVideoMetadata? = synchronized(lock) { _videos.value[songId] }

    fun videoFile(songId: String): File? =
        synchronized(lock) {
            val meta = _videos.value[songId] ?: return null
            File(videosDir, meta.fileName).takeIf { it.isFile && it.length() > 0L }
        }

    fun totalVideoBytes(songIds: Collection<String>): Long =
        synchronized(lock) {
            val map = _videos.value
            songIds.distinct().sumOf { map[it]?.fileSize ?: 0L }
        }

    fun saveVideo(
        songId: String,
        tempFile: File,
        mimeType: String,
        width: Int?,
        height: Int,
        sourceVideoId: String,
    ): ZnipeVideoMetadata {
        synchronized(lock) {
            videosDir.mkdirs()
            val safeId = safeFileId(songId)
            val ext = extensionForVideoMime(mimeType)
            val fileName = "$safeId$ext"
            val target = File(videosDir, fileName)
            _videos.value[songId]?.let { previous ->
                if (previous.fileName != fileName) File(videosDir, previous.fileName).delete()
            }
            if (target.exists()) target.delete()
            if (!tempFile.renameTo(target)) {
                tempFile.copyTo(target, overwrite = true)
                tempFile.delete()
            }
            val size = target.length()
            check(size >= MIN_VIDEO_BYTES) { "Downloaded video is too small ($size bytes)" }
            val meta =
                ZnipeVideoMetadata(
                    songId = songId,
                    fileName = fileName,
                    mimeType = mimeType,
                    width = width,
                    height = height,
                    fileSize = size,
                    sourceVideoId = sourceVideoId,
                )
            val metaFile = File(videosDir, "$safeId$META_SUFFIX")
            metaFile.writeText(json.encodeToString(meta))
            _videos.value = _videos.value + (songId to meta)
            return meta
        }
    }

    fun deleteVideo(songId: String): Boolean {
        synchronized(lock) {
            val existing = _videos.value[songId]
            val safeId = safeFileId(songId)
            val metaFile = File(videosDir, "$safeId$META_SUFFIX")
            val videoDeleted =
                if (existing != null) {
                    val file = File(videosDir, existing.fileName)
                    !file.exists() || file.delete()
                } else {
                    videosDir
                        .listFiles { _, name -> name.startsWith("$safeId.") && !name.endsWith(META_SUFFIX) }
                        .orEmpty()
                        .all { !it.exists() || it.delete() }
                }
            metaFile.delete()
            if (existing != null) {
                _videos.value = _videos.value - songId
            }
            return videoDeleted
        }
    }

    fun clearAll(): Boolean {
        synchronized(lock) {
            val ok =
                videosDir.listFiles().orEmpty().all { file ->
                    !file.exists() || file.delete()
                }
            _videos.value = emptyMap()
            return ok
        }
    }

    fun attachOfflineVideo(
        songId: String,
        resource: PlaybackResource,
    ): PlaybackResource {
        val meta = getMetadata(songId) ?: return resource
        val file = videoFile(songId) ?: return resource
        return resource.copy(
            videoUrl = file.toURI().toString(),
            videoMimeType = meta.mimeType,
            videoWidth = meta.width,
            videoHeight = meta.height,
            videoContentLengthBytes = meta.fileSize,
            availableVideoHeights = listOf(meta.height),
            requireBoundedRange = false,
            useRangeChunks = false,
        )
    }

    private fun safeFileId(songId: String): String = songId.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun extensionForVideoMime(mimeType: String): String =
        when {
            mimeType.contains("webm", ignoreCase = true) -> ".webm"
            else -> ".mp4"
        }

    companion object {
        private const val META_SUFFIX = ".meta.json"
        private const val MIN_VIDEO_BYTES = 1024L
        private const val TAG = "ZnipeVideoStore"
    }
}
