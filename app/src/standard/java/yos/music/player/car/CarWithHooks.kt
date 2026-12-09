package yos.music.player.car

import android.content.Context
import android.os.Bundle
import androidx.media3.session.MediaSession

object CarWithHooks {
    fun initApplication(context: Context) = Unit
    fun onMediaSessionCreated(session: MediaSession) = Unit
    fun isConnected(): Boolean = false
    fun isExternalPlayBlocked(): Boolean = false
    fun onUserExplicitPlay() = Unit
    fun onSongChanged() = Unit
    fun onQueueChanged() = Unit
    fun logArtwork(detail: String) = Unit
    fun probeArtwork(session: MediaSession?): String = ""
    fun probePlayerArtwork(session: MediaSession?): String = ""
    fun publishCompatMetadata(
        context: Context,
        session: MediaSession?,
        item: androidx.media3.common.MediaItem?,
        artworkJpeg: ByteArray?,
        coverUrl: String?
    ): String = ""
    fun appendCarControlExtras(
        target: Bundle,
        favorited: Boolean,
        shuffle: Boolean,
        repeatMode: Int
    ) = Unit

    suspend fun consumePendingVoicePlay(context: Context): Boolean = false
    fun onPlaybackRestored(context: Context) = Unit
}
