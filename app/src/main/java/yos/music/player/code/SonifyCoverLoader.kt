package yos.music.player.code

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
// 用 session 包的 BitmapLoader（它继承 common 的同名接口）：
// MediaSession.Builder.setBitmapLoader 的参数在两个包里都有同名类型，实到这里两边都能赋值。
import androidx.media3.session.BitmapLoader
import coil.imageLoader
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Size
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.Executors

/**
 * Media3 会话自定义封面加载器。
 *
 * 为什么必须有它：`MediaSession` 把曲目元数据下发给 legacy 控制器（车机 / 通知栏 /
 * MediaSessionCompat 客户端）时，会调用 `BitmapLoader.loadBitmapFromMetadata()` 把
 * `artworkUri` 或 `artworkData` 解成 Bitmap，再塞进 `MediaMetadataCompat`
 * 的 `METADATA_KEY_ALBUM_ART`。Media3 1.4.0 的默认实现是
 * `CacheBitmapLoader(DataSourceBitmapLoader)`，它只会用 `DefaultDataSource` 打开 Uri：
 *
 *  - `content://media/external/audio/albumart/<albumId>`：Android 10+ 上这条
 *    MediaStore 旧封面通道基本已废弃，open 直接抛异常 → 位图拿不到 → 车机空白；
 *  - 裸文件路径（`/data/user/0/<pkg>/files/xxx.jpg`，`Uri.parse` 后 scheme 为 null）：
 *    `DefaultDataSource` 不认识，直接失败；
 *  - 只有 http(s)/file 才稳。
 *
 * Sonify 本地曲的 `thumb` 恰好就是前面两种形态，所以以前「改 artworkData 也没用」：
 * 只要加载器本身解不开 Uri，位图就永远进不了 MediaMetadataCompat。
 *
 * 这里用 App 自己的 Coil（带磁盘缓存）接管：content:// / file:// / 裸路径 / http(s)
 * 全部走同一条通路，失败后再用 `ContentResolver` 或 `BitmapFactory.decodeFile` 兜底。
 */
@Suppress("DEPRECATION")
@OptIn(UnstableApi::class)
class SonifyCoverLoader(context: Context) : BitmapLoader {

    private val appContext: Context = context.applicationContext

    override fun supportsMimeType(mimeType: String): Boolean =
        mimeType.startsWith("image/", ignoreCase = true)

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> = submit {
        BitmapFactory.decodeByteArray(data, 0, data.size)
            ?: throw IllegalArgumentException("decodeBitmap: bytes not decodable")
    }

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> = submit { loadBlocking(uri) }

    private fun loadBlocking(uri: Uri): Bitmap {
        // 1) Coil：走 App 已有的内存/磁盘图片缓存，content:// 与裸路径都能吃
        runCatching { coilLoad(uri) }.getOrNull()?.let { return it }

        // 2) file:// 或裸路径：直接解码
        val scheme = uri.scheme
        if (scheme == null || scheme == "file") {
            val path = uri.path ?: uri.toString()
            runCatching { BitmapFactory.decodeFile(path) }.getOrNull()?.let { return it }
            runCatching { BitmapFactory.decodeFile(File(path).absolutePath) }.getOrNull()?.let { return it }
        }

        // 3) content://：绕开 Coil 直接读到字节流
        if (scheme == "content") {
            runCatching {
                appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()?.let { return it }
        }

        // 4) http(s)：Coil 之外再退一次裸连接（部分 CDN 拒绝 Coil 的默认请求头）
        if (scheme == "http" || scheme == "https") {
            runCatching {
                java.net.URL(uri.toString()).openStream().use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            }.getOrNull()?.let { return it }
        }

        throw IllegalStateException("cover load failed: $uri")
    }

    /**
     * Coil 2 的 `ImageLoader.execute()` 是 **suspend** 函数，而 Media3 的 BitmapLoader 接口是
     * 阻塞式的（legacy stub 直接拿 future），所以这里用 `runBlocking` 把挂起调用桥接进来。
     * 调用点本来就在 SonifyCoverLoader 自己的线程池上，不会占用主线程。
     */
    private fun coilLoad(uri: Uri): Bitmap? = runBlocking {
        val request = ImageRequest.Builder(appContext)
            .data(uri)
            .size(Size(512, 512))
            .precision(Precision.INEXACT)
            .allowHardware(false)
            .build()
        val drawable = appContext.imageLoader.execute(request).drawable
        (drawable as? BitmapDrawable)?.bitmap
    }

    private fun <T> submit(block: () -> T): ListenableFuture<T> {
        val future = SettableFuture.create<T>()
        EXECUTOR.execute {
            try {
                future.set(block())
            } catch (t: Throwable) {
                future.setException(t)
            }
        }
        return future
    }

    private companion object {
        /** 加载都在后台线程：legacy stub 可能在主线程同步 get()，绝不能在调用线程里阻塞。 */
        private val EXECUTOR = Executors.newFixedThreadPool(2) { runnable ->
            Thread(runnable, "sonify-cover-loader").apply { isDaemon = true }
        }
    }
}
