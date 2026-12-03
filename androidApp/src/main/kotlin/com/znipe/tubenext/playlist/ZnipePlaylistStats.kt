package com.znipe.tubenext.playlist

import com.metrolist.android.playback.DownloadQueueState
import com.metrolist.android.playback.DownloadRequest
import com.metrolist.android.playback.isRunnable
import com.metrolist.shared.model.SongItem
import com.znipe.tubenext.download.ZnipeVideoMetadata
import java.util.Locale

data class ZnipePlaylistDownloadStats(
    val totalSongs: Int,
    val downloadedAudioSongs: Int,
    val downloadedVideoSongs: Int,
    val activeDownloadSongs: Int,
    val queuedDownloadSongs: Int,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val isTotalEstimated: Boolean,
) {
    val isDownloading: Boolean get() = activeDownloadSongs > 0 || queuedDownloadSongs > 0
    val isFullyDownloadedWithVideo: Boolean
        get() = totalSongs > 0 && downloadedAudioSongs >= totalSongs && downloadedVideoSongs >= totalSongs

    val progress: Float
        get() =
            when {
                totalSongs == 0 -> 0f
                totalBytes > 0L -> (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                else -> (downloadedVideoSongs.toFloat() / totalSongs.toFloat()).coerceIn(0f, 1f)
            }
}

internal fun computePlaylistDownloadStats(
    songs: List<SongItem>,
    totalTrackCount: Int,
    audioSizesById: Map<String, Long>,
    videosById: Map<String, ZnipeVideoMetadata>,
    requests: List<DownloadRequest>,
): ZnipePlaylistDownloadStats {
    val uniqueSongs = songs.filter { !it.isUnavailable && !it.isLocal && it.id.isNotBlank() }.distinctBy { it.id }
    val effectiveTotalSongs = maxOf(uniqueSongs.size, totalTrackCount)
    val requestsById = requests.associateBy { it.song.id }

    var downloadedAudioSongs = 0
    var downloadedVideoSongs = 0
    var activeDownloadSongs = 0
    var queuedDownloadSongs = 0

    val knownCompleteSizes = mutableListOf<Long>()
    uniqueSongs.forEach { song ->
        val audioSize = audioSizesById[song.id]
        val videoMeta = videosById[song.id]
        if (audioSize != null) downloadedAudioSongs++
        if (videoMeta != null) downloadedVideoSongs++
        if (audioSize != null && videoMeta != null) {
            knownCompleteSizes += (audioSize + videoMeta.fileSize)
        }
    }

    val avgCompleteBytes =
        if (knownCompleteSizes.isNotEmpty()) {
            knownCompleteSizes.average().toLong()
        } else {
            DEFAULT_ESTIMATED_SONG_BYTES
        }

    var downloadedBytes = 0L
    var totalBytes = 0L
    var isEstimated = effectiveTotalSongs > uniqueSongs.size

    uniqueSongs.forEach { song ->
        val storedAudio = audioSizesById[song.id] ?: 0L
        val storedVideo = videosById[song.id]?.fileSize ?: 0L
        val storedTotal = storedAudio + storedVideo
        val hasBoth = song.id in audioSizesById && song.id in videosById

        val req = requestsById[song.id]
        if (req != null && req.state.isRunnable) {
            if (req.state == DownloadQueueState.RUNNING) activeDownloadSongs++ else queuedDownloadSongs++
            val currentSongBytes = maxOf(storedTotal, req.downloadedBytes)
            downloadedBytes += currentSongBytes
            val reqTotal = req.totalBytes
            if (reqTotal != null && reqTotal > 0L) {
                totalBytes += maxOf(currentSongBytes, reqTotal)
            } else {
                isEstimated = true
                totalBytes += maxOf(currentSongBytes, estimateSongBytes(song, avgCompleteBytes))
            }
        } else {
            downloadedBytes += storedTotal
            if (hasBoth) {
                totalBytes += storedTotal
            } else {
                isEstimated = true
                totalBytes += maxOf(storedTotal, estimateSongBytes(song, avgCompleteBytes))
            }
        }
    }

    if (effectiveTotalSongs > uniqueSongs.size) {
        val remaining = effectiveTotalSongs - uniqueSongs.size
        totalBytes += remaining * avgCompleteBytes
    }

    return ZnipePlaylistDownloadStats(
        totalSongs = effectiveTotalSongs,
        downloadedAudioSongs = downloadedAudioSongs,
        downloadedVideoSongs = downloadedVideoSongs,
        activeDownloadSongs = activeDownloadSongs,
        queuedDownloadSongs = queuedDownloadSongs,
        downloadedBytes = downloadedBytes,
        totalBytes = totalBytes,
        isTotalEstimated = isEstimated,
    )
}

private fun estimateSongBytes(
    song: SongItem,
    fallbackAvgBytes: Long,
): Long {
    val duration = song.duration?.takeIf { it > 0L } ?: return fallbackAvgBytes
    return (duration * ESTIMATED_1080P_BYTES_PER_SECOND).coerceAtLeast(MIN_ESTIMATED_SONG_BYTES)
}

fun formatStorageSize(bytes: Long): String {
    val safe = bytes.coerceAtLeast(0L)
    return if (safe < BYTES_PER_GIB) {
        String.format(Locale.getDefault(), "%.1f MB", safe / BYTES_PER_MIB.toDouble())
    } else {
        String.format(Locale.getDefault(), "%.2f GB", safe / BYTES_PER_GIB.toDouble())
    }
}

private const val BYTES_PER_MIB = 1024L * 1024L
private const val BYTES_PER_GIB = 1024L * 1024L * 1024L
private const val ESTIMATED_1080P_BYTES_PER_SECOND = 460_000L
private const val DEFAULT_ESTIMATED_SONG_BYTES = 95L * 1024 * 1024
private const val MIN_ESTIMATED_SONG_BYTES = 8L * 1024 * 1024
