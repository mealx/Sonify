package yos.music.player.car

import android.content.Context
import android.graphics.BitmapFactory
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
// Media3 1.4.0 自带一份 vendored 的 legacy 兼容层（不是 androidx.media 的
// android.support.v4.*）。会话里那个 sessionCompat 字段就是这个类型，
// cast 成别的包会直接 ClassCastException —— 上一版就是栽在这里。
import androidx.media3.session.legacy.MediaMetadataCompat
import androidx.media3.session.legacy.MediaSessionCompat
import androidx.media3.common.MediaItem
import androidx.media3.session.MediaSession
import java.lang.reflect.Field

/**
 * 直接往 legacy `MediaSessionCompat` 里写元数据。
 *
 * 为什么需要这一步：探针在真机上证明了
 *   PLAYER artworkData=16 KB 320x320   （播放器里确实有封面）
 *   VIEW   metadata=null ×32           （legacy 会话里始终没有元数据）
 * 即 Media3 1.4.0 的 `MediaSessionLegacyStub` 在本机并没有把元数据发布出去
 * （它只在有 legacy controller 连上时刷新；CarWith 只是通过 MediaSessionManager
 *  旁观，不算 controller，于是永远空白）。
 *
 * 车机的媒体卡片读不到会话里的图，就只能显示占位图；QPlay 那套 JSON 只负责歌名/列表。
 *
 * 所以这里绕开 Media3，自己组一份 `MediaMetadataCompat` 塞进去：
 * 位图（320px，ARGB ≈ 400 KB，Binder 安全）走 `METADATA_KEY_ALBUM_ART` / `ART` /
 * `DISPLAY_ICON`，同时把 https 封面填进 `*_URI`——两条路都留，车机认哪条都能出图。
 */
@OptIn(UnstableApi::class)
object SessionCompatPublisher {

    private const val KEY_ALBUM_ART = MediaMetadataCompat.METADATA_KEY_ALBUM_ART
    private const val KEY_ART = MediaMetadataCompat.METADATA_KEY_ART
    private const val KEY_DISPLAY_ICON = MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON
    private const val KEY_ALBUM_ART_URI = MediaMetadataCompat.METADATA_KEY_ALBUM_ART_URI
    private const val KEY_ART_URI = MediaMetadataCompat.METADATA_KEY_ART_URI
    private const val KEY_DISPLAY_ICON_URI = MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON_URI

    /**
     * @param artworkJpeg 当前曲的 320px JPEG 封面（可为 null）
     * @param coverUrl    车机可加载的 http(s) 直链（可为 null）
     */
    fun publish(
        context: Context,
        session: MediaSession?,
        item: MediaItem?,
        artworkJpeg: ByteArray?,
        coverUrl: String?
    ): String {
        val compat = compatOf(session) ?: return "PUBLISH compat=null"
        val mediaItem = item ?: return "PUBLISH item=null"
        val meta = mediaItem.mediaMetadata

        val title = meta.title?.toString().orEmpty()
        val artist = meta.artist?.toString().orEmpty()
        val album = meta.albumTitle?.toString().orEmpty()

        val builder = MediaMetadataCompat.Builder()
        if (title.isNotEmpty()) builder.putString(MediaMetadataCompat.METADATA_KEY_TITLE, title)
        if (artist.isNotEmpty()) {
            builder.putString(MediaMetadataCompat.METADATA_KEY_ARTIST, artist)
            builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM_ARTIST, artist)
        }
        if (album.isNotEmpty()) builder.putString(MediaMetadataCompat.METADATA_KEY_ALBUM, album)
        builder.putLong(MediaMetadataCompat.METADATA_KEY_DURATION, meta.durationMs ?: 0L)

        var bitmapDesc = "null"
        if (artworkJpeg != null && artworkJpeg.isNotEmpty()) {
            // JPEG 头里读尺寸，避免再解一份大位图
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(artworkJpeg, 0, artworkJpeg.size, opts)
            bitmapDesc = "${opts.outWidth}x${opts.outHeight}"
            val bitmap = BitmapFactory.decodeByteArray(artworkJpeg, 0, artworkJpeg.size)
            if (bitmap != null) {
                builder.putBitmap(KEY_ALBUM_ART, bitmap)
                builder.putBitmap(KEY_ART, bitmap)
                builder.putBitmap(KEY_DISPLAY_ICON, bitmap)
            }
        }
        if (!coverUrl.isNullOrBlank()) {
            builder.putString(KEY_ALBUM_ART_URI, coverUrl)
            builder.putString(KEY_ART_URI, coverUrl)
            builder.putString(KEY_DISPLAY_ICON_URI, coverUrl)
        }

        val sessionCompat = compat as? MediaSessionCompat
            ?: return "PUBLISH compatType=${compat.javaClass.name}"

        return runCatching {
            sessionCompat.setMetadata(builder.build())
            sessionCompat.setActive(true)
            "PUBLISH ok title=$title bitmap=$bitmapDesc uri=${coverUrl.orEmpty()}"
        }.getOrElse { "PUBLISH failed: ${it.javaClass.simpleName}: ${it.message}" }
    }

    /** 反射拿 Media3 会话内部的 legacy `MediaSessionCompat`（同 QPlayLegacyQueueBlocker 的路径）。 */
    fun compatOf(session: MediaSession?): Any? {
        if (session == null) return null
        val impl = findField(session.javaClass, "impl")?.get(session) ?: return null
        val stub = findField(impl.javaClass, "sessionLegacyStub")?.get(impl) ?: return null
        return findField(stub.javaClass, "sessionCompat")?.get(stub)
    }

    private fun findField(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            runCatching { return cur.getDeclaredField(fieldName).apply { isAccessible = true } }
            cur = cur.superclass
        }
        return null
    }
}
