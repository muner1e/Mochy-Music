// ListQueue.kt

package com.mochyy.mochymusic.playback.queues

import androidx.media3.common.MediaItem
import com.mochyy.mochymusic.models.MediaMetadata

class ListQueue(
    val title: String? = null,
    val items: List<MediaItem>,
    val startIndex: Int = 0,
    val position: Long = 0L,
    /** Local playlist id when this queue was started from a playlist, so Mix It transitions and Spotify context attach to it. */
    val playlistId: String? = null,
    /** When true (sequential play of a Mix It playlist), turns off persistent shuffle so authored track pairs play in order. */
    val disableShuffle: Boolean = false,
    /** When true, the user tapped Shuffle on this list/playlist. */
    val startShuffled: Boolean = false,
) : Queue {
    override val preloadItem: MediaMetadata? = null

    override val firstSongId: String? get() = items.getOrNull(startIndex)?.mediaId

    override suspend fun getInitialStatus() = Queue.Status(
        title,
        if (startShuffled) items.shuffled() else items,
        if (startShuffled) 0 else startIndex,
        position,
    )

    override fun hasNextPage(): Boolean = false

    override suspend fun nextPage() = throw UnsupportedOperationException()
}
