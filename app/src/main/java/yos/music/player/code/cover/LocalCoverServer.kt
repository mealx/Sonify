package yos.music.player.code.cover

import java.io.BufferedOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 极简回环封面服务器：把当前曲的 JPEG 封面用 `http://127.0.0.1:<port>/cover/<key>.jpg` 暴露出去。
 *
 * 为什么需要：车机侧（CarWith）的媒体图只按 **http** 拉，`content://`、裸文件路径、
 * 甚至 https 都可能拉不到；同类适配项目（时音）实测通的做法就是把本地封面重写成回环 http。
 * Sonify 这边网络歌的封面是 https CDN 直链，车机仍不显示，所以这里补一条"一定能拉"的通道。
 *
 * 设计要点：
 *  - 只在有封面时懒启动，固定端口失败就退到系统临时端口；
 *  - 内存里只留最近若干张（每张 10~40 KB），不做磁盘落地；
 *  - 单线程 accept + 短连接，取不到就 404，不阻塞播放线程。
 */
object LocalCoverServer {

    private const val PREFERRED_PORT = 39411
    private const val MAX_CACHED = 24

    private val covers = object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>): Boolean =
            size > MAX_CACHED
    }

    @Volatile
    private var port: Int = -1

    @Volatile
    private var started = false

    /** 把 mediaId（可能是裸路径）压成 URL 安全且稳定的缓存键。 */
    fun keyFor(mediaId: String): String {
        val safe = mediaId.replace(Regex("[^A-Za-z0-9]"), "_").take(48)
        return safe + "_" + Integer.toHexString(mediaId.hashCode())
    }

    /** 放进缓存并返回可加载的 http 直链；启动失败返回 null。 */
    @Synchronized
    fun publish(key: String, jpeg: ByteArray): String? {
        if (jpeg.isEmpty()) return null
        synchronized(covers) { covers[key] = jpeg }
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

    @Synchronized
    private fun ensureStarted() {
        if (started) return
        started = true
        val socket = runCatching { ServerSocket(PREFERRED_PORT, 8, InetAddress.getByName("127.0.0.1")) }
            .recoverCatching { ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) }
            .getOrNull() ?: return
        port = socket.localPort
        val worker = Executors.newSingleThreadExecutor { r ->
            Thread(r, "sonify-cover-http").apply { isDaemon = true }
        }
        worker.execute {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: continue
                runCatching { serve(client) }
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        client.soTimeout = 3000
        val input = client.getInputStream().bufferedReader()
        val requestLine = input.readLine() ?: return
        // 读到空行为止，避免把请求头留在缓冲里
        while (true) {
            val line = input.readLine() ?: break
            if (line.isEmpty()) break
        }
        val path = requestLine.split(' ').getOrNull(1).orEmpty()
        val key = path.substringAfterLast('/', "").removeSuffix(".jpg")
        val body = synchronized(covers) { covers[key] }

        val out = BufferedOutputStream(client.getOutputStream())
        if (body == null) {
            out.write(
                ("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                    .toByteArray()
            )
        } else {
            val head = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: image/jpeg\r\n" +
                "Content-Length: ${body.size}\r\n" +
                "Cache-Control: no-store\r\n" +
                "Connection: close\r\n\r\n"
            out.write(head.toByteArray())
            out.write(body)
        }
        out.flush()
    }
}
