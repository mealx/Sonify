package yos.music.player.code.cover

import android.util.Log
import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * 极简回环封面服务器：把当前曲的 JPEG 封面用 `http://127.0.0.1:<port>/cover/<key>.jpg` 暴露出去。
 *
 * 为什么需要：车机侧（CarWith）的媒体图只按 **http** 拉，`content://`、裸文件路径、
 * 甚至 https 都可能拉不到；同类适配项目（时音）实测通的做法就是把本地封面重写成回环 http。
 *
 * 实车反馈：切歌瞬间封面能出来零点几秒就被覆盖 → 说明**取图这一步已经通了**，
 * 问题在后一次渲染拿到了别的东西。所以这里对每个请求都记一行日志
 * （方法/路径/状态/字节数），下次日志能直接看出车机请求了几次、哪一次是 404。
 *
 * 并发：4 线程 accept 池。车机常同时要"卡片封面 + 背景模糊图"两张，
 * 单线程串行容易让第二张超时，而超时的表现正是"图闪一下又变回占位"。
 */
object LocalCoverServer {

    private const val TAG = "SonifyCoverHttp"
    private const val PREFERRED_PORT = 39411
    private const val MAX_CACHED = 24

    private val covers = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > MAX_CACHED
    }

    @Volatile
    private var latestKey: String? = null

    @Volatile
    private var port: Int = -1

    @Volatile
    private var started = false

    private val requestSeq = AtomicInteger(0)

    /** 把 mediaId（可能是裸路径）压成 URL 安全且稳定的缓存键。 */
    fun keyFor(mediaId: String): String {
        val safe = mediaId.replace(Regex("[^A-Za-z0-9]"), "_").take(48)
        return safe + "_" + Integer.toHexString(mediaId.hashCode())
    }

    /** 放进缓存并返回可加载的 http 直链；启动失败返回 null。 */
    @Synchronized
    fun publish(key: String, jpeg: ByteArray): String? {
        if (jpeg.isEmpty()) return null
        synchronized(covers) {
            covers[key] = jpeg
            latestKey = key
        }
        ensureStarted()
        val p = port
        if (p <= 0) return null
        return "http://127.0.0.1:$p/cover/$key.jpg"
    }

    fun urlFor(key: String?): String? {
        if (key.isNullOrBlank()) return null
        val hit = synchronized(covers) { covers.containsKey(key) }
        val p = port
        if (!hit || p <= 0) return null
        return "http://127.0.0.1:$p/cover/$key.jpg"
    }

    /** 永远指向最新一张封面的稳定地址（策略 b 用）。 */
    fun currentUrl(): String? {
        val p = port
        val hasLatest = synchronized(covers) { latestKey != null }
        if (!hasLatest || p <= 0) return null
        return "http://127.0.0.1:$p/cover/current.jpg"
    }

    /** 策略 c 用：最近一次落盘的 file:// 地址。 */
    @Volatile
    var latestFileUri: String? = null
        private set

    fun publishFile(uri: String?) {
        latestFileUri = uri
    }

    @Synchronized
    private fun ensureStarted() {
        if (started) return
        started = true
        val socket = runCatching { ServerSocket(PREFERRED_PORT, 16, InetAddress.getByName("127.0.0.1")) }
            .recoverCatching { ServerSocket(0, 16, InetAddress.getByName("127.0.0.1")) }
            .getOrNull()
        if (socket == null) {
            log("bind failed on 127.0.0.1:$PREFERRED_PORT")
            return
        }
        port = socket.localPort
        log("listening on 127.0.0.1:$port")
        val pool = Executors.newFixedThreadPool(4) { r ->
            Thread(r, "sonify-cover-http").apply { isDaemon = true }
        }
        pool.execute {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: continue
                runCatching { pool.execute { runCatching { serve(client) }; runCatching { client.close() } } }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 4000
        val input = client.getInputStream().bufferedReader()
        val requestLine = input.readLine() ?: return
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
        }

        val parts = requestLine.split(' ')
        val method = parts.getOrNull(0).orEmpty().uppercase()
        val rawPath = parts.getOrNull(1).orEmpty()
        val path = URLDecoder.decode(rawPath.substringBefore('?'), "UTF-8")
        val fileName = path.substringAfterLast('/', "")
        val key = fileName.removeSuffix(".jpg")

        val body = synchronized(covers) {
            when {
                key == "current" -> latestKey?.let { covers[it] }
                else -> covers[key]
            }
        }
        val seq = requestSeq.incrementAndGet()

        val out = BufferedOutputStream(client.getOutputStream())
        if (body == null) {
            log("#$seq $method $path 404 (cached=${synchronized(covers) { covers.size }} latest=$latestKey)")
            out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
        } else {
            log("#$seq $method $path 200 ${body.size}B")
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray())
            if (method != "HEAD") out.write(body)
        }
        out.flush()
    }

    private fun log(message: String) {
        Log.i(TAG, message)
        runCatching { yos.music.player.car.CarWithHooks.logArtwork("HTTP-REQ $message") }
    }
}
