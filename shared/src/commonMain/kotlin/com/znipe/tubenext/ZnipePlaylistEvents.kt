package com.znipe.tubenext

import com.metrolist.shared.model.SongItem
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

object ZnipePlaylistEvents {
    private val _songsAdded = MutableSharedFlow<List<SongItem>>(extraBufferCapacity = 64)
    val songsAdded: SharedFlow<List<SongItem>> = _songsAdded.asSharedFlow()

    fun notifySongsAdded(songs: List<SongItem>) {
        if (songs.isNotEmpty()) {
            _songsAdded.tryEmit(songs)
        }
    }
}
