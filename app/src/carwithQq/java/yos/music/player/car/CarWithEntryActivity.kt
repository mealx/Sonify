package yos.music.player.car

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper

class CarWithEntryActivity : Activity() {
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        QQBridgeLog.init(applicationContext)
        handleIncoming(intent)
        // 保持 800ms 透明前台窗口，确保冷启动拉起播放服务不受 Android 12+ 后台限制
        mainHandler.postDelayed({ if (!isFinishing) finish() }, 800L)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) handleIncoming(intent)
    }

    private fun handleIncoming(intent: Intent) {
        val data = intent.data
        QQBridgeLog.log("entry", "action=${intent.action} data=${intent.dataString}")
        if (data != null && data.scheme.equals("qqmusicactive", ignoreCase = true)) {
            val keyword = data.getQueryParameter("search_key")?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: data.getQueryParameter("keyword")?.trim()?.takeIf { it.isNotEmpty() }
                ?: data.getQueryParameter("query")?.trim()?.takeIf { it.isNotEmpty() }
            if (keyword != null) {
                SonifyQQBridge.playByKeyword(applicationContext, keyword)
            } else {
                // 只带 p={"cmd":"open"} 且无词属于纯唤醒，预热控制器即可
                SonifyQQBridge.warmupControllerAsync(applicationContext)
            }
            return
        }
        val extraKeyword = listOf("search_key", "keyword", "query", "song_name", "song")
            .firstNotNullOfOrNull { intent.getStringExtra(it)?.trim()?.takeIf(String::isNotEmpty) }
        if (extraKeyword != null) {
            SonifyQQBridge.playByKeyword(applicationContext, extraKeyword)
        }
    }
}
