package com.znipe.tubenext.download

import android.content.Context
import com.metrolist.android.playback.AudioCacheManager
import com.metrolist.android.playback.AudioDownloadControl
import com.metrolist.android.playback.DownloadSpaceBudget
import com.metrolist.android.playback.DownloadTransferException
import com.metrolist.android.playback.downloadWithRangeFallback
import com.metrolist.android.playback.forAudioDownload
import com.metrolist.android.playback.playbackAudioQuality
import com.metrolist.android.playback.withCancellableAudioCall
import com.metrolist.android.playback.withSabrDownloadControl
import com.metrolist.innertubex.extraction.ContentHints
import com.metrolist.innertubex.sabr.ExperimentalSabrApi
import com.metrolist.innertubex.sabr.SabrChunk
import com.metrolist.innertubex.sabr.SabrVideoStream
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.model.isPodcast
import com.metrolist.shared.network.sharedOkHttpClient
import com.metrolist.shared.playback.IncompleteAudioDownloadException
import com.metrolist.shared.playback.PlaybackFailureClassifier
import com.metrolist.shared.playback.TokenlessStreamRenewal
import com.metrolist.shared.playback.findPlaybackHttpStatusCode
import com.metrolist.shared.state.GlobalYouTube
import com.metrolist.shared.state.GlobalYouTubeRepository
import com.metrolist.shared.youtube.extraction.models.toContentHints
import com.metrolist.shared.youtube.logging.MetrolistInnerTubeLogger
import com.metrolist.shared.youtube.playback.PlaybackResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import timber.log.Timber
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicLong

class ZnipeVideoDownloader(
    private val context: Context,
    private val videoStore: ZnipeVideoDownloadStore,
    private val client: OkHttpClient = sharedOkHttpClient,
) {
    suspend fun downloadSongWithVideo(
        song: SongItem,
        audioCacheManager: AudioCacheManager,
        control: AudioDownloadControl? = null,
        resolveResource: (suspend (SongItem, Boolean) -> PlaybackResource?)? = null,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit = { _, _ -> },
    ) = withContext(Dispatchers.IO) {
        if (!audioCacheManager.isDownloaded(song.id)) {
            runCatching { audioCacheManager.downloadCachedSong(song, control) }
        }
        if (audioCacheManager.isDownloaded(song.id) && videoStore.hasVideo(song.id)) return@withContext

        val excludedProfiles = mutableSetOf<String>()
        var lastFailure: Exception? = null
        repeat(DOWNLOAD_ATTEMPTS) { attempt ->
            currentCoroutineContext().ensureActive()
            control?.awaitIfPaused()
            if (control?.isCancelled == true) throw CancellationException("Download cancelled")

            if (attempt > 0) {
                delay(RETRY_BACKOFF_MS.getOrElse(attempt - 1) { RETRY_BACKOFF_MS.last() })
                currentCoroutineContext().ensureActive()
                control?.awaitIfPaused()
                if (control?.isCancelled == true) throw CancellationException("Download cancelled")
            }

            val refresh = attempt > 0
            val preferSabr = attempt >= DOWNLOAD_ATTEMPTS - 1
            var resolvedResource: PlaybackResource? = null
            var resolvedHints = song.toContentHints(wantVideo = !song.isPodcast).forVideoDownload1080p(preferSabr = preferSabr)

            try {
                val resolved =
                    if (resolveResource != null) {
                        resolveResource(song, refresh)?.let { it to resolvedHints }
                    } else {
                        resolveVideoResourceInternal(
                            song = song,
                            refresh = refresh,
                            preferSabr = preferSabr,
                            excludedProfiles = excludedProfiles.toSet(),
                        )
                    }
                        ?: throw DownloadTransferException(IllegalStateException("Unable to resolve stream for ${song.id}"))

                val resource = resolved.first
                resolvedResource = resource
                resolvedHints = resolved.second

                val needAudio = !audioCacheManager.isDownloaded(song.id)
                val needVideo = !videoStore.hasVideo(song.id) && resource.hasVideo

                if (!needAudio && !needVideo) return@withContext

                val audioDownloaded = AtomicLong(0L)
                val videoDownloaded = AtomicLong(0L)
                val audioTotal = AtomicLong(resource.contentLengthBytes ?: 0L)
                val videoTotal =
                    AtomicLong(
                        resource.sabrVideoBootstrap?.selectedVideoContentLengthBytes
                            ?: resource.videoContentLengthBytes
                            ?: 0L,
                    )

                fun reportCombinedProgress() {
                    val down = audioDownloaded.get() + videoDownloaded.get()
                    val aTot = audioTotal.get()
                    val vTot = videoTotal.get()
                    val total =
                        when {
                            needAudio && needVideo && aTot > 0L && vTot > 0L -> aTot + vTot
                            needAudio && !needVideo && aTot > 0L -> aTot
                            !needAudio && needVideo && vTot > 0L -> vTot
                            else -> null
                        }
                    onProgress(down, total)
                }

                // Download audio first, then 1080p video sequentially to avoid YouTube concurrency throttling
                // and preserve already-completed audio across video retries.
                if (needAudio) {
                    audioCacheManager.downloadSong(
                        song = song,
                        resource = resource,
                        control = control,
                    ) { downloaded, total ->
                        audioDownloaded.set(downloaded)
                        if (total != null && total > 0L) audioTotal.set(total)
                        reportCombinedProgress()
                    }
                    audioDownloaded.set(maxOf(audioDownloaded.get(), audioTotal.get()))
                }

                currentCoroutineContext().ensureActive()
                control?.awaitIfPaused()
                if (control?.isCancelled == true) throw CancellationException("Download cancelled")

                if (needVideo) {
                    downloadVideoTrack(song, resource, control) { downloaded, total ->
                        videoDownloaded.set(downloaded)
                        if (total != null && total > 0L) videoTotal.set(total)
                        reportCombinedProgress()
                    }
                }
                return@withContext
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (control?.isCancelled == true) throw e
                lastFailure = e
                val failedResource = resolvedResource
                if (failedResource != null) {
                    if (failedResource.profileId.isNotBlank() && failedResource.profileId != "unknown") {
                        excludedProfiles.add(failedResource.profileId)
                    }
                    runCatching {
                        GlobalYouTubeRepository.streamResolver?.reportPlaybackFailure(
                            videoId = failedResource.musicVideoId ?: failedResource.videoId,
                            clientName = failedResource.clientName,
                            responseCode = e.findPlaybackHttpStatusCode(),
                            profileId = failedResource.profileId,
                            hints = resolvedHints,
                            category = PlaybackFailureClassifier.fromThrowable(e),
                        )
                    }
                }
                Timber.tag(TAG).w(
                    e,
                    "1080p download attempt %d/%d failed songId=%s profile=%s",
                    attempt + 1,
                    DOWNLOAD_ATTEMPTS,
                    song.id,
                    failedResource?.profileId,
                )
            }
        }
        throw lastFailure ?: DownloadTransferException(IllegalStateException("Download failed for ${song.id}"))
    }

    suspend fun resolveVideoResource(
        song: SongItem,
        refresh: Boolean,
    ): PlaybackResource? =
        resolveVideoResourceInternal(
            song = song,
            refresh = refresh,
            preferSabr = false,
            excludedProfiles = emptySet(),
        )?.first

    private suspend fun resolveVideoResourceInternal(
        song: SongItem,
        refresh: Boolean,
        preferSabr: Boolean,
        excludedProfiles: Set<String>,
    ): Pair<PlaybackResource, ContentHints>? {
        val resolver = GlobalYouTubeRepository.streamResolver ?: return null
        val quality = playbackAudioQuality()
        val hints1080 = song.toContentHints(wantVideo = !song.isPodcast).forVideoDownload1080p(preferSabr = preferSabr)

        suspend fun attemptResolve(
            targetExcluded: Set<String>,
            forceRefresh: Boolean,
        ): Pair<PlaybackResource, ContentHints>? {
            val primary =
                runCatching {
                    resolver.resolveRemote(
                        song.id,
                        hints1080,
                        quality,
                        sourceSong = song,
                        refresh = forceRefresh,
                        excludedProfiles = targetExcluded,
                    )
                }.getOrNull()
            if (primary != null && primary.hasVideo) return primary to hints1080

            if (!song.isPodcast) {
                val directVideo =
                    runCatching {
                        resolver.resolveRemote(
                            song.id,
                            hints1080,
                            quality,
                            sourceSong = null,
                            refresh = forceRefresh,
                            excludedProfiles = targetExcluded,
                        )
                    }.getOrNull()
                if (directVideo != null && directVideo.hasVideo) return directVideo to hints1080
            }

            if (primary != null) return primary to hints1080
            val audioHints = song.toContentHints().forAudioDownload(preferSabr = preferSabr)
            return runCatching {
                resolver.resolveRemote(
                    song.id,
                    audioHints,
                    quality,
                    sourceSong = song,
                    refresh = forceRefresh,
                    excludedProfiles = targetExcluded,
                )
            }.getOrNull()?.let { it to audioHints }
        }

        val result = attemptResolve(excludedProfiles, refresh)
        if (result != null || excludedProfiles.isEmpty()) return result
        return attemptResolve(emptySet(), true)
    }

    @OptIn(ExperimentalSabrApi::class)
    private suspend fun downloadVideoTrack(
        song: SongItem,
        resource: PlaybackResource,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ) {
        val tempDir = File(context.cacheDir, "znipe-video-tmp").apply { mkdirs() }
        val safeId = song.id.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val tempFile = File(tempDir, "$safeId.video.tmp")
        try {
            val mimeType =
                if (resource.hasSabrVideo) {
                    downloadSabrVideo(resource, tempFile, control, onProgress)
                } else if (resource.hasDirectVideo) {
                    downloadDirectVideo(resource, tempFile, control, onProgress)
                } else {
                    throw DownloadTransferException(IllegalArgumentException("No downloadable video stream for ${song.id}"))
                }

            currentCoroutineContext().ensureActive()
            control?.awaitIfPaused()
            check(control?.isCancelled != true) { "Download cancelled" }

            videoStore.saveVideo(
                songId = song.id,
                tempFile = tempFile,
                mimeType = mimeType,
                width = resource.videoWidth,
                height = resource.videoHeight ?: DEFAULT_TARGET_HEIGHT,
                sourceVideoId = resource.musicVideoId ?: resource.videoId,
            )
        } finally {
            tempFile.delete()
        }
    }

    @OptIn(ExperimentalSabrApi::class)
    private suspend fun downloadSabrVideo(
        resource: PlaybackResource,
        tempFile: File,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): String {
        val initialBootstrap = requireNotNull(resource.sabrVideoBootstrap)
        val expectedLength = initialBootstrap.selectedVideoContentLengthBytes ?: resource.videoContentLengthBytes
        val spaceBudget = DownloadSpaceBudget(MIN_FREE_SPACE_BYTES) { tempFile.parentFile?.usableSpace ?: 0L }
        var current = resource
        var written = 0L
        var positionMs = 0L
        var lastProgressBytes = 0L
        var renewed = false

        withSabrDownloadControl(control) {
            tempFile.outputStream().buffered().use { output ->
                while (true) {
                    val currentBootstrap = requireNotNull(current.sabrVideoBootstrap)
                    val sessionStartMs = positionMs
                    var needsRenewal = false

                    SabrVideoStream(
                        httpClient = GlobalYouTube.client,
                        bootstrap = currentBootstrap,
                        playbackPositionMs = { positionMs },
                        initialPlayerTimeMs = sessionStartMs,
                        logger = MetrolistInnerTubeLogger,
                    ).chunks()
                        .transformWhile<SabrChunk, Unit> { chunk ->
                            currentCoroutineContext().ensureActive()
                            control?.awaitIfPaused()
                            if (control?.isCancelled == true) error("Download cancelled")
                            if (chunk.startRange > written || (!renewed && chunk.startRange != written)) {
                                throw IncompleteAudioDownloadException("SABR video download has a gap or overlapping bytes")
                            }
                            if (chunk.endRangeExclusive > written) {
                                val overlap = (written - chunk.startRange).toInt().coerceAtLeast(0)
                                val count = chunk.data.size - overlap
                                if (count > 0) {
                                    spaceBudget.beforeWrite(count)
                                    output.write(chunk.data, overlap, count)
                                    written += count
                                }
                                val start = chunk.startMs
                                val duration = chunk.durationMs
                                if (start != null && duration != null && start >= 0L && duration >= 0L && start <= Long.MAX_VALUE - duration) {
                                    positionMs = maxOf(positionMs, start + duration)
                                }
                                if (written - lastProgressBytes >= PROGRESS_STEP_BYTES) {
                                    lastProgressBytes = written
                                    onProgress(written, expectedLength)
                                }
                            }
                            val expectedForCurrent =
                                currentBootstrap.selectedVideoContentLengthBytes ?: current.videoContentLengthBytes
                            needsRenewal =
                                TokenlessStreamRenewal.needsRenewal(current) &&
                                positionMs - sessionStartMs >= TokenlessStreamRenewal.RENEW_AFTER_MEDIA_MS &&
                                positionMs < currentBootstrap.durationMs &&
                                written != expectedForCurrent
                            !needsRenewal
                        }.collect {}

                    if (!needsRenewal) break

                    val resolver =
                        GlobalYouTubeRepository.streamResolver
                            ?: throw IncompleteAudioDownloadException("SABR video download renewal is unavailable")
                    val renewHints =
                        ContentHints(
                            wantVideo = true,
                            maxVideoHeight = DEFAULT_TARGET_HEIGHT,
                            sabrFirst = true,
                            playbackClientOverrideId = current.profileId.removeSuffix("__nopo").removeSuffix("__po"),
                        ).withStreamCapabilities(allowHls = false, allowSabr = true, allowBoundedRange = true)
                    val fresh =
                        resolver.resolveRemote(
                            current.musicVideoId ?: current.videoId,
                            renewHints,
                            playbackAudioQuality(),
                            refresh = true,
                        )
                    if (!current.hasSameSabrVideo(fresh)) {
                        throw IncompleteAudioDownloadException("Renewed SABR download changed video representation")
                    }
                    current = fresh
                    renewed = true
                }
            }
        }
        if (written < MIN_VIDEO_BYTES || (expectedLength != null && written != expectedLength)) {
            throw IncompleteAudioDownloadException("SABR video ended before completion ($written / $expectedLength)")
        }
        onProgress(written, expectedLength ?: written)
        return current.videoMimeType?.substringBefore(';') ?: resource.videoMimeType?.substringBefore(';') ?: "video/mp4"
    }

    private fun PlaybackResource.hasSameSabrVideo(other: PlaybackResource): Boolean {
        val first = sabrVideoBootstrap ?: return false
        val second = other.sabrVideoBootstrap ?: return false
        val firstFormat = first.selectedVideoFormat ?: return false
        val secondFormat = second.selectedVideoFormat ?: return false
        return first.videoId == second.videoId &&
            firstFormat.lastModified > 0L &&
            firstFormat == secondFormat &&
            first.durationMs == second.durationMs &&
            (first.selectedVideoContentLengthBytes ?: videoContentLengthBytes) ==
            (second.selectedVideoContentLengthBytes ?: other.videoContentLengthBytes)
    }

    private suspend fun downloadDirectVideo(
        resource: PlaybackResource,
        tempFile: File,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): String {
        val url = requireNotNull(resource.videoUrl)
        return downloadWithRangeFallback(
            control = control,
            range = { downloadDirectVideoRanges(resource, url, tempFile, control, onProgress) },
            single = { downloadDirectVideoSingle(resource, url, tempFile, control, onProgress) },
            onRangeFailure = { Timber.tag(TAG).w(it, "video range download failed, falling back to single stream") },
        )
    }

    private suspend fun downloadDirectVideoRanges(
        resource: PlaybackResource,
        url: String,
        tempFile: File,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): String? {
        val probed = if (resource.videoContentLengthBytes == null) probeVideoLength(url, resource.headers, control) else null
        val totalBytes = resource.videoContentLengthBytes ?: probed?.first ?: return null
        if (totalBytes <= 0L) return null
        val chunkSize = VIDEO_RANGE_CHUNK_BYTES
        val chunkCount = (totalBytes + chunkSize - 1) / chunkSize
        if (chunkCount <= 1) return null

        RandomAccessFile(tempFile, "rw").use { it.setLength(totalBytes) }
        val downloadedBytes = AtomicLong(0L)
        val spaceBudget = DownloadSpaceBudget(MIN_FREE_SPACE_BYTES) { tempFile.parentFile?.usableSpace ?: 0L }
        val mimeType = arrayOf(probed?.second)

        coroutineScope {
            val nextStart = AtomicLong(0L)
            List(PARALLEL_RANGE_DOWNLOADS) {
                async(Dispatchers.IO) {
                    while (true) {
                        val start = nextStart.getAndAdd(chunkSize)
                        if (start >= totalBytes) break
                        val end = minOf(start + chunkSize - 1, totalBytes - 1)
                        val type =
                            downloadVideoRangeChunk(
                                url = url,
                                headers = resource.headers,
                                tempFile = tempFile,
                                start = start,
                                end = end,
                                totalBytes = totalBytes,
                                downloadedBytes = downloadedBytes,
                                spaceBudget = spaceBudget,
                                control = control,
                                onProgress = onProgress,
                            )
                        synchronized(mimeType) { if (mimeType[0] == null) mimeType[0] = type }
                    }
                }
            }.awaitAll()
        }
        onProgress(totalBytes, totalBytes)
        return mimeType[0] ?: resource.videoMimeType?.substringBefore(';') ?: "video/mp4"
    }

    private suspend fun downloadVideoRangeChunk(
        url: String,
        headers: Map<String, String>,
        tempFile: File,
        start: Long,
        end: Long,
        totalBytes: Long,
        downloadedBytes: AtomicLong,
        spaceBudget: DownloadSpaceBudget,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): String? {
        var attempts = 0
        var chunkProgress = 0L
        while (true) {
            attempts++
            try {
                val request = buildVideoRequest(url, headers, "bytes=$start-$end")
                return withCancellableAudioCall(client.newCall(request), control) { response ->
                    if (response.code != 206) error("HTTP ${response.code}")
                    val body = response.body
                    val expectedBytes = end - start + 1
                    RandomAccessFile(tempFile, "rw").use { output ->
                        output.seek(start)
                        body.byteStream().use { input ->
                            val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                            var lastProgressBytes = downloadedBytes.get()
                            var chunkBytes = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                control?.awaitIfPaused()
                                if (control?.isCancelled == true) error("Download cancelled")
                                val read = input.read(buffer)
                                if (read == -1) break
                                check(chunkBytes + read <= expectedBytes) { "Video range exceeded requested size" }
                                spaceBudget.beforeWrite(read)
                                output.write(buffer, 0, read)
                                chunkBytes += read
                                val newBytes = (chunkBytes - chunkProgress).coerceAtLeast(0L)
                                if (newBytes > 0L) {
                                    chunkProgress += newBytes
                                    val current = downloadedBytes.addAndGet(newBytes)
                                    if (current - lastProgressBytes >= PROGRESS_STEP_BYTES) {
                                        lastProgressBytes = current
                                        onProgress(current, totalBytes)
                                    }
                                }
                            }
                            check(chunkBytes == expectedBytes) { "Incomplete video range chunk" }
                        }
                    }
                    body.contentType()?.toString()?.substringBefore(';')
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (control?.isCancelled == true || attempts >= MAX_RANGE_ATTEMPTS) throw e
                delay(RANGE_RETRY_BACKOFF_MS * attempts)
                control?.awaitIfPaused()
            }
        }
    }

    private suspend fun downloadDirectVideoSingle(
        resource: PlaybackResource,
        url: String,
        tempFile: File,
        control: AudioDownloadControl?,
        onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
    ): String {
        val totalExpected = resource.videoContentLengthBytes
        val rangeHeader = if (resource.requireBoundedRange && totalExpected != null && totalExpected > 0L) "bytes=0-${totalExpected - 1}" else null
        val spaceBudget = DownloadSpaceBudget(MIN_FREE_SPACE_BYTES) { tempFile.parentFile?.usableSpace ?: 0L }
        return withCancellableAudioCall(client.newCall(buildVideoRequest(url, resource.headers, rangeHeader)), control) { response ->
            if (!response.isSuccessful) error("HTTP ${response.code}")
            val body = response.body
            val totalBytes = totalExpected ?: body.contentLength().takeIf { it > 0L }
            tempFile.outputStream().use { output ->
                body.byteStream().use { input ->
                    val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                    var downloaded = 0L
                    var lastProgress = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        control?.awaitIfPaused()
                        if (control?.isCancelled == true) error("Download cancelled")
                        val read = input.read(buffer)
                        if (read == -1) break
                        spaceBudget.beforeWrite(read)
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastProgress >= PROGRESS_STEP_BYTES) {
                            lastProgress = downloaded
                            onProgress(downloaded, totalBytes)
                        }
                    }
                    check(downloaded >= MIN_VIDEO_BYTES && (totalBytes == null || downloaded == totalBytes)) {
                        "Incomplete video download ($downloaded / $totalBytes)"
                    }
                    onProgress(downloaded, totalBytes ?: downloaded)
                }
            }
            body.contentType()?.toString()?.substringBefore(';') ?: resource.videoMimeType?.substringBefore(';') ?: "video/mp4"
        }
    }

    private suspend fun probeVideoLength(
        url: String,
        headers: Map<String, String>,
        control: AudioDownloadControl?,
    ): Pair<Long, String?>? =
        runCatching {
            withCancellableAudioCall(client.newCall(buildVideoRequest(url, headers, "bytes=0-0")), control) { response ->
                if (response.code != 206) return@withCancellableAudioCall null
                val total = response.header("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: return@withCancellableAudioCall null
                val mime = response.body.contentType()?.toString()?.substringBefore(';')
                total to mime
            }
        }.getOrNull()

    private fun buildVideoRequest(
        url: String,
        headers: Map<String, String>,
        range: String?,
    ): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (k, v) -> builder.header(k, v) }
        if (range != null) builder.header("Range", range)
        return builder.build()
    }

    companion object {
        private const val DEFAULT_TARGET_HEIGHT = 1080
        private const val DOWNLOAD_ATTEMPTS = 4
        private const val PARALLEL_RANGE_DOWNLOADS = 2
        private const val MAX_RANGE_ATTEMPTS = 3
        private const val VIDEO_RANGE_CHUNK_BYTES = 4L * 1024 * 1024
        private const val PROGRESS_STEP_BYTES = 256L * 1024
        private const val DOWNLOAD_BUFFER_BYTES = 64 * 1024
        private const val MIN_VIDEO_BYTES = 1024L
        private const val MIN_FREE_SPACE_BYTES = 16L * 1024 * 1024
        private const val RANGE_RETRY_BACKOFF_MS = 500L
        private val RETRY_BACKOFF_MS = longArrayOf(1_500L, 3_500L, 7_000L)
        private const val TAG = "ZnipeVideoDownloader"
    }
}

private fun ContentHints.forVideoDownload1080p(preferSabr: Boolean = false): ContentHints =
    copy(
        wantVideo = true,
        maxVideoHeight = 1080,
        playbackClientOverrideId = null,
        sabrFirst = preferSabr,
    ).withStreamCapabilities(allowHls = false, allowSabr = true, allowBoundedRange = true)
