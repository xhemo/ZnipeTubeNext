package com.znipe.tubenext.playlist

import com.metrolist.android.playback.SongDownloadManager
import com.metrolist.shared.db.MusicDatabase
import com.metrolist.shared.db.entities.PlaylistEntity
import com.metrolist.shared.db.isHistoryPlaylistId
import com.metrolist.shared.model.SongItem
import com.metrolist.shared.playlist.removeSongsFromStoredPlaylist
import com.metrolist.shared.state.GlobalYouTubeRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Removes [songs] from every editable playlist they appear in and deletes their local audio and
 * 1080p video downloads. Returns the IDs for which local download deletion failed.
 */
suspend fun removeSongsFromPlaylistsAndDeleteDownloads(
    songs: List<SongItem>,
    database: MusicDatabase,
    songDownloadManager: SongDownloadManager,
): Set<String> =
    withContext(Dispatchers.IO) {
        val uniqueSongs = songs.distinctBy { it.id }
        if (uniqueSongs.isEmpty()) return@withContext emptySet()

        val dao = database.dao()
        val systemPlaylistIds =
            setOf(
                PlaylistEntity.LIKED_PLAYLIST_ID,
                PlaylistEntity.DOWNLOADED_PLAYLIST_ID,
                PlaylistEntity.WEEKLY_MOST_PLAYLIST_ID,
                PlaylistEntity.MONTHLY_MOST_PLAYLIST_ID,
            )
        val songsByPlaylist = linkedMapOf<String, MutableList<SongItem>>()
        uniqueSongs.forEach { song ->
            dao.playlistSongMaps(song.id).forEach { map ->
                if (map.playlistId !in systemPlaylistIds && !isHistoryPlaylistId(map.playlistId)) {
                    songsByPlaylist
                        .getOrPut(map.playlistId) { mutableListOf() }
                        .add(
                            song.copy(
                                playlistLocalMappingId = map.id,
                                playlistSetVideoId = map.setVideoId,
                            ),
                        )
                }
            }
        }

        songsByPlaylist.forEach { (playlistId, playlistSongs) ->
            val playlist = dao.findPlaylistEntity(playlistId) ?: return@forEach
            if (!playlist.isEditable) return@forEach
            removeSongsFromStoredPlaylist(
                database = database,
                repository = GlobalYouTubeRepository.instance,
                playlistId = playlist.browseId ?: playlist.id,
                songs = playlistSongs,
            ).onFailure { error ->
                Timber.tag(TAG).w(error, "Failed removing songs from playlist %s", playlist.id)
            }
        }

        val failed = linkedSetOf<String>()
        uniqueSongs.forEach { song ->
            if (!songDownloadManager.removeDownload(song)) {
                failed.add(song.id)
            }
        }
        failed
    }

private const val TAG = "ZnipeDownloadedRemoval"
