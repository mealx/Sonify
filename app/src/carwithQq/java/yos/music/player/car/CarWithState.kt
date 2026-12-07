package yos.music.player.car

import android.content.Context
import android.database.ContentObserver
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import yos.music.player.code.MediaController
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object QQBridgeLog {
    const val BUILD = "sonify-carwith-qq-1"
    private const val TAG = "QQBridge"
    private const val LOG_FILE = "qq_bridge.log"
    private const val MAX_LINES = 800
    private val writeLock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    var appContext: Context? = null
        private set

    fun init(context: Context) {
        if (appContext != null) return
        appContext = context.applicationContext
        log("build", "$BUILD pkg=${context.packageName}")
    }

    fun log(event: String, detail: String) {
        val line = "$event $detail"
        Log.i(TAG, line)
        val ctx = appContext ?: return
        runCatching {
            val dir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
            val file = File(dir, LOG_FILE)
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
            synchronized(writeLock) {
                file.appendText("$stamp $line\n")
                if (file.length() > 256 * 1024) {
                    val lines = file.readLines()
                    if (lines.size > MAX_LINES) {
                        file.writeText(lines.takeLast(MAX_LINES).joinToString("\n") + "\n")
                    }
                }
            }
        }
    }

    fun toast(message: String) {
        val ctx = appContext ?: return
        mainHandler.post { Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show() }
    }
}

object CarWithState {
    private const val NIGHT_KEY = "ucar_night_mode"

    @Volatile
    var isConnected: Boolean = false
        private set

    @Volatile
    var nightMode: Int = -1
        private set

    private var started = false
    private var observer: ContentObserver? = null

    fun init(context: Context) {
        if (started) return
        started = true
        val app = context.applicationContext
        runCatching {
            val dm = app.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager ?: return
            isConnected = hasCarDisplay(dm)
            nightMode = if (isConnected) readNightMode(app) else -1
            dm.registerDisplayListener(
                object : DisplayManager.DisplayListener {
                    override fun onDisplayAdded(displayId: Int) = refresh(app, dm)
                    override fun onDisplayRemoved(displayId: Int) = refresh(app, dm)
                    override fun onDisplayChanged(displayId: Int) = refresh(app, dm)
                },
                Handler(Looper.getMainLooper())
            )
            val uri = Settings.Global.getUriFor(NIGHT_KEY) ?: return
            val target = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    if (isConnected) nightMode = readNightMode(app)
                }
            }
            app.contentResolver.registerContentObserver(uri, true, target)
            observer = target
        }
    }

    private fun refresh(context: Context, dm: DisplayManager) {
        val wasConnected = isConnected
        isConnected = hasCarDisplay(dm)
        nightMode = if (isConnected) readNightMode(context) else -1
        if (!wasConnected && isConnected) {
            QQBridgeLog.log("state", "CarWith 已连接 night=$nightMode")
            SonifyQQBridge.onCarWithConnected(context)
        } else if (wasConnected && !isConnected) {
            QQBridgeLog.log("state", "CarWith 断开 → 触发防外放保护")
            SonifyQQBridge.onCarWithDisconnected()
            CarWithDisconnectGuard.onCarWithDisconnected()
        }
    }

    private fun hasCarDisplay(dm: DisplayManager): Boolean = runCatching {
        dm.displays.any { d ->
            val name = d?.name?.lowercase() ?: return@any false
            name.contains("carlink") || name.contains("ucar")
        }
    }.getOrDefault(false)

    private fun readNightMode(context: Context): Int = runCatching {
        Settings.Global.getInt(context.contentResolver, NIGHT_KEY, -1)
    }.getOrDefault(-1)
}

/**
 * CarWith 断开防外放：立即暂停 + 5s 静默窗拦截车机 teardown 补发的 PLAY + 0.6/1.6/3.0s 复查补停。
 * 用户在 Sonify 界面主动点击播放或重新点歌时立即解除。
 */
object CarWithDisconnectGuard {
    private const val QUIET_WINDOW_MS = 5_000L
    private val recheckDelaysMs = longArrayOf(600L, 1_600L, 3_000L)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var quietUntilUptimeMs: Long = 0L

    @Volatile
    private var generation: Long = 0L

    fun onCarWithDisconnected() {
        val gen = ++generation
        quietUntilUptimeMs = SystemClock.uptimeMillis() + QUIET_WINDOW_MS
        mainHandler.post {
            pauseIfPlaying("立即暂停")
            for (delay in recheckDelaysMs) {
                mainHandler.postDelayed({
                    if (gen != generation) return@postDelayed
                    pauseIfPlaying("+${delay}ms 复查")
                }, delay)
            }
        }
    }

    fun onUserExplicitPlay() {
        if (quietUntilUptimeMs != 0L) {
            generation++
            quietUntilUptimeMs = 0L
            QQBridgeLog.log("disconnect", "用户主动起播：解除静默窗并撤销补停复查")
        }
    }

    fun isExternalPlayBlocked(): Boolean {
        val blocked = SystemClock.uptimeMillis() < quietUntilUptimeMs
        if (blocked) QQBridgeLog.log("disconnect", "静默窗内拦截外部 PLAY 指令")
        return blocked
    }

    private fun pauseIfPlaying(why: String) {
        val ctrl = MediaController.mediaControl ?: return
        if (ctrl.isPlaying || ctrl.playWhenReady) {
            runCatching { ctrl.pause() }
            QQBridgeLog.log("disconnect", "$why：已暂停播放器")
        }
    }
}
