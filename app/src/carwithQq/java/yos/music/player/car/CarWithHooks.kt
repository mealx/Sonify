package yos.music.player.car

import android.content.Context
import android.os.Bundle
import androidx.media3.common.Player
import androidx.media3.session.MediaSession

object CarWithHooks {
    const val META_PLAY_MODE = "ucar.media.metadata.PLAY_MODE"
    const val META_COLLECT_STATE = "ucar.media.metadata.COLLECT_STATE"

    @Volatile
    private var lastSongChangedAt = 0L

    fun initApplication(context: Context) {
        QQBridgeLog.init(context)
        CarWithState.init(context)
        QQBridgeLog.log("artwork", "MODE ${yos.music.player.BuildConfig.COVER_MODE}")
    }

    fun onMediaSessionCreated(session: MediaSession) {
        QPlayLegacyQueueBlocker.install(session)
        // 挂一个系统 MediaController 观察者：它收到 onMetadataChanged 的内容 === 车机读到的内容
        QQBridgeLog.appContext?.let { SonifySessionProbe.startFrameworkWatcher(it, session) }
    }

    fun isConnected(): Boolean = CarWithState.isConnected

    fun isExternalPlayBlocked(): Boolean = CarWithDisconnectGuard.isExternalPlayBlocked()

    fun onUserExplicitPlay() = CarWithDisconnectGuard.onUserExplicitPlay()

    fun onSongChanged() {
        // 去重：一次切歌里 artwork 与 Media3 各推一次，重复事件会让车机重复重渲染，
        // 而重渲染正是「封面闪一下就变回占位」的触发点。
        val now = System.currentTimeMillis()
        if (now - lastSongChangedAt < 900L) return
        lastSongChangedAt = now
        QQEventBus.pushEvent("API_EVENT_PLAY_SONG_CHANGED")
    }

    fun onQueueChanged() = QQEventBus.pushEvent("API_EVENT_PLAY_LIST_CHANGED")

    /** 封面链路诊断：写进 qq_bridge.log 的 `artwork` 行，车机没封面时先看这里。 */
    fun logArtwork(detail: String) = QQBridgeLog.log("artwork", detail)

    /**
     * 把**实际下发给车机的 legacy 元数据**读回来打日志（是否带 ALBUM_ART 位图、尺寸、artworkUri）。
     * 车机没封面时，这一行能直接区分「我们没发位图」和「我们发了车机不用」。
     */
    fun probeArtwork(session: MediaSession?): String = SonifySessionProbe.describeArtwork(session)

    /** 播放器当前 MediaItem 上到底有没有 artworkData（判断「写了没」）。 */
    fun probePlayerArtwork(session: MediaSession?): String = SonifySessionProbe.describePlayerArtwork(session)

    /**
     * 直接把元数据写进 legacy `MediaSessionCompat`。
     * Media3 的 legacy stub 在本机不发布（探针实证 `VIEW metadata=null` ×32），
     * 车机因此拿不到封面位图；这里自己补上。
     */
    fun publishCompatMetadata(
        context: Context,
        session: MediaSession?,
        item: androidx.media3.common.MediaItem?,
        artworkJpeg: ByteArray?,
        coverUrl: String?
    ): String = SessionCompatPublisher.publish(context, session, item, artworkJpeg, coverUrl)

    /**
     * 车机歌词页循环键与收藏键读这两个 metadata extras；缺键车机会把按钮画成灰色不可用。
     * CarWith PLAY_MODE 编码：0=随机, 1=单曲, 2=列表循环。
     */
    fun appendCarControlExtras(
        target: Bundle,
        favorited: Boolean,
        shuffle: Boolean,
        repeatMode: Int
    ) {
        val carMode = when {
            shuffle -> 0L
            repeatMode == Player.REPEAT_MODE_ONE -> 1L
            else -> 2L
        }
        target.putLong(META_PLAY_MODE, carMode)
        target.putString(META_COLLECT_STATE, if (favorited) "1" else "0")
    }

    suspend fun consumePendingVoicePlay(context: Context): Boolean =
        SonifyQQBridge.consumePendingVoicePlay(context)

    fun onPlaybackRestored(context: Context) =
        SonifyQQBridge.onPlaybackRestored(context)
}
