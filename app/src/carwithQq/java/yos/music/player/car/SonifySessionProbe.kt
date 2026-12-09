package yos.music.player.car

import android.graphics.Bitmap
import androidx.media3.session.MediaSession
import java.lang.reflect.Field

/**
 * 车机（CarWith / 小米媒体中心）读的是 **legacy `MediaSessionCompat`**，不是 Media3 的原生
 * `MediaSession`。也就是说，真正决定车机能不能出封面的，是 Media3 的
 * `MediaSessionLegacyStub` 通过 `BitmapLoader` 解出来、塞进 `MediaMetadataCompat` 的那份元数据。
 *
 * 手机端好看 ≠ 车机有图：手机端画封面用的是 App 自己的 Coil + `thumb`，
 * 车机端只认这份 compat 元数据。所以需要一个探针，把「实际下发出去的那份」读回来看。
 *
 * 反射路径（Media3 1.4.0，与 QPlayLegacyQueueBlocker 同一条）：
 *   MediaSession.impl.sessionLegacyStub.sessionCompat.getMetadata()
 */
object SonifySessionProbe {

    private const val KEY_ALBUM_ART = "android.media.metadata.ALBUM_ART"
    private const val KEY_ART = "android.media.metadata.ART"
    private const val KEY_DISPLAY_ICON = "android.media.metadata.DISPLAY_ICON"
    private const val KEY_ALBUM_ART_URI = "android.media.metadata.ALBUM_ART_URI"
    private const val KEY_ART_URI = "android.media.metadata.ART_URI"

    /**
     * 把当前 legacy 会话元数据里的封面情况压成一行，写进 qq_bridge.log。
     *
     * 典型输出：
     *   VIEW art=320x320 art2=320x320 icon=320x320 uri=content://... keys=[...]
     * 或：
     *   VIEW art=null art2=null icon=null uri=https://... keys=[...]
     *
     * `art=null` 而 `uri` 有值 → 位图没进 compat（加载器/尺寸问题）；
     * `art=320x320` 但车机仍空白 → 车机不认这份元数据或去重丢了，问题在上层不在我们。
     */
    fun describeArtwork(session: MediaSession?): String {
        if (session == null) return "VIEW session=null"
        return runCatching {
            val impl = findField(session.javaClass, "impl")?.get(session)
                ?: return "VIEW impl=null"
            val stub = findField(impl.javaClass, "sessionLegacyStub")?.get(impl)
                ?: return "VIEW legacyStub=null"
            val compat = findField(stub.javaClass, "sessionCompat")?.get(stub)
                ?: return "VIEW sessionCompat=null"
            val metadata = invokeNoArg(compat, "getMetadata")
                ?: return "VIEW metadata=null"

            val keys = (invokeNoArg(metadata, "keySet") as? Set<*>)
                ?.joinToString(",") { it.toString().substringAfterLast('.') }
                .orEmpty()

            fun bmp(key: String): String {
                val value = invokeWithString(metadata, "getBitmap", key)
                return if (value is Bitmap) "${value.width}x${value.height}" else "null"
            }

            fun str(key: String): String =
                (invokeWithString(metadata, "getString", key) as? String).orEmpty()

            "VIEW art=${bmp(KEY_ALBUM_ART)} art2=${bmp(KEY_ART)} icon=${bmp(KEY_DISPLAY_ICON)} " +
                "uri=${str(KEY_ALBUM_ART_URI)} uri2=${str(KEY_ART_URI)} keys=[$keys]"
        }.getOrElse { "VIEW probe-failed: ${it.javaClass.simpleName}: ${it.message}" }
    }

    /**
     * 播放器侧的真实状态：确认「我们确实把封面写进了当前 MediaItem」。
     * 与 [describeArtwork] 对照，就能判断是「没写进去」还是「写进去了但没发布出去」。
     */
    fun describePlayerArtwork(session: MediaSession?): String {
        if (session == null) return "PLAYER session=null"
        return runCatching {
            val item = session.player.currentMediaItem ?: return "PLAYER item=null"
            val meta = item.mediaMetadata
            val bytes = meta.artworkData?.size ?: 0
            val dims = meta.artworkData?.let { data ->
                val opts = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                android.graphics.BitmapFactory.decodeByteArray(data, 0, data.size, opts)
                "${opts.outWidth}x${opts.outHeight}"
            } ?: "-"
            "PLAYER mediaId=${item.mediaId} artworkData=${bytes}B ${dims} artworkUri=${meta.artworkUri}"
        }.getOrElse { "PLAYER probe-failed: ${it.javaClass.simpleName}: ${it.message}" }
    }

    /**
     * 用 **系统 `android.media.session.MediaController`** 绑到自己的会话上，
     * 被动接收 `onMetadataChanged`——这和 CarWith / 通知栏 / 锁屏拿到的完全是同一份数据。
     *
     * 这是唯一能证明「车机那头到底有没有封面」的探针：
     *  · 打出 `FW art=320x320` → 会话里有图，车机不显示是它自己的事；
     *  · 打出 `FW art=null`   → 会话里确实没图，问题在我们发布这一段。
     */
    fun startFrameworkWatcher(context: android.content.Context, session: MediaSession?) {
        if (session == null) {
            QQBridgeLog.log("artwork", "FW skip: session=null")
            return
        }
        runCatching {
            val compat = SessionCompatPublisher.compatOf(session)
            if (compat == null) {
                QQBridgeLog.log("artwork", "FW skip: sessionCompat=null")
                return
            }
            val compatToken = invokeNoArg(compat, "getSessionToken")
            if (compatToken == null) {
                QQBridgeLog.log("artwork", "FW skip: compatToken=null")
                return
            }
            val fwToken = invokeNoArg(compatToken, "getToken")
                as? android.media.session.MediaSession.Token
            if (fwToken == null) {
                QQBridgeLog.log("artwork", "FW skip: fwToken=null (${compatToken.javaClass.name})")
                return
            }

            val controller = android.media.session.MediaController(context, fwToken)
            controller.registerCallback(
                object : android.media.session.MediaController.Callback() {
                    override fun onMetadataChanged(metadata: android.media.MediaMetadata?) {
                        QQBridgeLog.log("artwork", "FW ${describeFramework(metadata)}")
                    }

                    override fun onSessionDestroyed() {
                        QQBridgeLog.log("artwork", "FW destroyed")
                    }
                },
                android.os.Handler(android.os.Looper.getMainLooper())
            )
            QQBridgeLog.log(
                "artwork",
                "FW watcher attached, initial=${describeFramework(controller.metadata)}"
            )
        }.onFailure {
            QQBridgeLog.log("artwork", "FW watcher failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    private fun describeFramework(metadata: android.media.MediaMetadata?): String {
        if (metadata == null) return "metadata=null"
        val keys = metadata.keySet().joinToString(",") { it.substringAfterLast('.') }
        fun bmp(key: String): String {
            val value = runCatching { metadata.getBitmap(key) }.getOrNull()
            return if (value is Bitmap) "${value.width}x${value.height}" else "null"
        }
        fun str(key: String): String = runCatching { metadata.getString(key) }.getOrNull().orEmpty()
        return "art=${bmp(KEY_ALBUM_ART)} art2=${bmp(KEY_ART)} icon=${bmp(KEY_DISPLAY_ICON)} " +
            "uri=${str(KEY_ALBUM_ART_URI)} uri2=${str(KEY_ART_URI)} keys=[$keys]"
    }

    private fun compatOf(session: MediaSession?): Any? = SessionCompatPublisher.compatOf(session)

    // ---------- 反射小工具 ----------

    private fun findField(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            runCatching { return cur.getDeclaredField(fieldName).apply { isAccessible = true } }
            cur = cur.superclass
        }
        return null
    }

    private fun invokeNoArg(target: Any, method: String): Any? = runCatching {
        val m = target.javaClass.methods.firstOrNull { it.name == method && it.parameterCount == 0 }
            ?: return null
        m.isAccessible = true
        m.invoke(target)
    }.getOrNull()

    private fun invokeWithString(target: Any, method: String, arg: String): Any? = runCatching {
        val m = target.javaClass.methods.firstOrNull {
            it.name == method && it.parameterCount == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: return null
        m.isAccessible = true
        m.invoke(target, arg)
    }.getOrNull()
}
