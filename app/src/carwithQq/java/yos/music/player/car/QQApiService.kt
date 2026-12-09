package yos.music.player.car

import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.util.concurrent.CopyOnWriteArrayList

class QQApiService : Service() {
    override fun onCreate() {
        super.onCreate()
        QQBridgeLog.init(applicationContext)
        QQBridgeLog.log("service", "created pkg=$packageName")
        // 车机绑定即预热 MediaController，冷启动时无需手动点播即可让歌词页按钮可用
        SonifyQQBridge.warmupControllerAsync(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder {
        QQBridgeLog.log("service", "bound action=${intent?.action}")
        return QQApiBinder(applicationContext)
    }
}

class QQApiBinder(private val context: Context) : Binder() {
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onTransact(code: Int, data: Parcel, replyTo: Parcel?, flags: Int): Boolean {
        return when (code) {
            TX_EXECUTE -> {
                data.enforceInterface(DESCRIPTOR)
                val cmd = data.readString().orEmpty()
                val args = if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data) else null
                val res = handleSync(cmd, args)
                replyTo?.writeNoException()
                writeBundle(replyTo, res)
                true
            }
            TX_EXECUTE_ASYNC -> {
                data.enforceInterface(DESCRIPTOR)
                val cmd = data.readString().orEmpty()
                val args = if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data) else null
                val callback = data.readStrongBinder()
                replyTo?.writeNoException()
                ioScope.launch {
                    val res = handleAsync(cmd, args)
                    sendReturn(callback, res)
                }
                true
            }
            TX_REGISTER, TX_UNREGISTER -> {
                data.enforceInterface(DESCRIPTOR)
                // 入参顺序固定：先 List<String> 再 listener
                val events = data.createStringArrayList()
                val listener = data.readStrongBinder()
                if (code == TX_REGISTER) QQEventBus.register(listener, events)
                else QQEventBus.unregister(listener)
                QQBridgeLog.log(
                    "event",
                    "${if (code == TX_REGISTER) "register" else "unregister"} events=$events"
                )
                replyTo?.writeNoException()
                writeBundle(replyTo, Bundle().apply { putInt(KEY_CODE, CODE_OK) })
                true
            }
            else -> super.onTransact(code, data, replyTo, flags)
        }
    }

    private fun handleSync(cmd: String, args: Bundle?): Bundle {
        QQBridgeLog.log("cmd", "$cmd from=${callerPackage()}")
        return when (cmd) {
            "requestAuth" -> Bundle().apply {
                putInt(KEY_CODE, CODE_OK)
                args?.getString("encryptString")?.let { putString("encryptString", it) }
            }
            "hi" -> Bundle().apply { putInt(KEY_CODE, CODE_OK) }
            "getCurrentSong" -> {
                val song = SonifyQQBridge.currentSongJson()
                // 车机每次轮询都记一行：id + 我们实际给出的封面地址（排查"图闪一下就没"）
                QQBridgeLog.log(
                    "artwork",
                    "JSON id=${song?.optString("id")} cover=${song?.optJSONObject("album")?.optString("coverUri")}"
                )
                if (song == null) errorCode(ERR_UNKNOWN) else ok(song.toString())
            }
            "getPlayList" -> {
                val (items, more) = SonifyQQBridge.queuePage(args?.getInt("page", 0) ?: 0)
                reply(items, more)
            }
            "playSongId" -> handlePlay(args, "songIdList", useIndex = false)
            "playSongIdAtIndex" -> handlePlay(args, "songIdList", useIndex = true)
            "playSongMid" -> handlePlay(args, "midList", useIndex = false)
            "playSongMidAtIndex" -> handlePlay(args, "midList", useIndex = true)
            "playSongLocalPath" -> handlePlay(args, "pathList", useIndex = false)
            "setPlayMode" -> {
                // 语音侧编码：0=顺序, 1=单曲, 2=随机（与车机 metadata 编码相反）
                when (args?.getInt("playMode", -1)) {
                    0 -> SonifyQQBridge.setPlayModeSequential(context)
                    1 -> SonifyQQBridge.setPlayModeSingle(context)
                    2 -> SonifyQQBridge.setPlayModeShuffle(context)
                    else -> return errorCode(ERR_BAD_ARGUMENT)
                }
                ok("[]")
            }
            "playMusic", "resumeMusic" -> {
                SonifyQQBridge.controlPlay(context)
                ok("[]")
            }
            "pauseMusic", "stopMusic" -> {
                SonifyQQBridge.controlPause()
                ok("[]")
            }
            "skipToNext" -> {
                SonifyQQBridge.controlNext()
                ok("[]")
            }
            "skipToPrevious" -> {
                SonifyQQBridge.controlPrevious()
                ok("[]")
            }
            else -> ok("[]")
        }
    }

    private suspend fun handleAsync(cmd: String, args: Bundle?): Bundle {
        QQBridgeLog.log("cmdAsync", "$cmd from=${callerPackage()}")
        return when (cmd) {
            "getFolderList", "getUserFolderList" -> {
                val folderId = args?.getString("folderId").orEmpty()
                val folderType = args?.getInt("folderType", 0) ?: 0
                val page = args?.getInt("page", 0) ?: 0
                val (items, more) = SonifyQQBridge.foldersFor(folderId, folderType, page)
                reply(items, more)
            }
            "getSongList", "getUserSongList" -> {
                val folderId = args?.getString("folderId").orEmpty()
                val folderType = args?.getInt("folderType", -1) ?: -1
                val page = args?.getInt("page", 0) ?: 0
                val (items, more) = SonifyQQBridge.songPage(folderId, folderType, page)
                reply(items, more)
            }
            else -> handleSync(cmd, args)
        }
    }

    private fun handlePlay(args: Bundle?, primaryKey: String, useIndex: Boolean): Bundle {
        val spoken = args?.getString("keyword")?.takeIf { it.isNotBlank() }
            ?: args?.getString("query")?.takeIf { it.isNotBlank() }
        val list = extractList(args, primaryKey)
        if (!spoken.isNullOrBlank() && list.isNullOrEmpty()) {
            SonifyQQBridge.playByKeyword(context, spoken)
            return ok("[]")
        }
        if (list.isNullOrEmpty()) return errorCode(ERR_BAD_ARGUMENT)
        val idx = (if (useIndex) args?.getInt("index", 0) ?: 0 else 0).coerceIn(0, list.lastIndex)
        val ref = list[idx]

        // 1. 优先命中已发给车机的浏览/队列缓存，完整重建整栏队列
        if (SonifyQQBridge.playFromCarSelection(context, list, idx)) {
            return ok("[]")
        }

        // 2. 车机/手机小爱下发了 QQ songmid 或纯数字 songid：异步反查歌名再搜酷狗播放
        QQBridgeLog.log("xiaoai", "池中无命中 ref=$ref，转 QQ 单曲反查")
        ioScope.launch {
            val kw = XiaoaiResolve.keywordForRef(ref) ?: spoken
            if (kw.isNullOrBlank()) {
                QQBridgeLog.log("xiaoai", "反查失败 ref=$ref")
                QQBridgeLog.toast("未能解析小爱点播的歌曲")
            } else {
                QQBridgeLog.log("xiaoai", "反查成功 ref=$ref → $kw")
                SonifyQQBridge.playByKeyword(context, kw)
            }
        }
        return ok("[]")
    }

    private fun extractList(args: Bundle?, primaryKey: String): ArrayList<String>? {
        val keys = if (primaryKey == "midList") {
            listOf("midList", "mids", "songMids", "songMidList")
        } else {
            listOf("songIdList", "idList", "midList", "pathList")
        }
        for (k in keys) {
            args?.getStringArrayList(k)?.takeIf { it.isNotEmpty() }?.let { return it }
        }
        val single = listOf("songId", "songMid", "mid", "id", "path")
            .firstNotNullOfOrNull { args?.getString(it)?.takeIf(String::isNotBlank) }
        return single?.let { arrayListOf(it) }
    }

    private fun callerPackage(): String = runCatching {
        val uid = Binder.getCallingUid()
        context.packageManager.getPackagesForUid(uid)?.joinToString("|")?.ifEmpty { "uid=$uid" }
            ?: "uid=$uid"
    }.getOrDefault("uid=?")

    private fun reply(data: JSONArray, hasMore: Boolean) = Bundle().apply {
        putInt(KEY_CODE, CODE_OK)
        putString("data", data.toString())
        putBoolean("hasMore", hasMore)
    }

    private fun ok(data: String) = Bundle().apply {
        putInt(KEY_CODE, CODE_OK)
        putString("data", data)
        putBoolean("hasMore", false)
    }

    private fun errorCode(code: Int) = Bundle().apply {
        putInt(KEY_CODE, code)
        putString("error", "sonify")
    }

    private fun writeBundle(replyTo: Parcel?, bundle: Bundle?) {
        if (replyTo == null) return
        if (bundle == null) {
            replyTo.writeInt(0)
            return
        }
        replyTo.writeInt(1)
        bundle.writeToParcel(replyTo, 0)
    }

    private fun sendReturn(callback: IBinder?, bundle: Bundle) {
        if (callback == null) return
        val out = Parcel.obtain()
        try {
            out.writeInterfaceToken(CALLBACK_DESCRIPTOR)
            out.writeInt(1)
            bundle.writeToParcel(out, 0)
            callback.transact(TX_CALLBACK_RETURN, out, null, IBinder.FLAG_ONEWAY)
        } catch (e: Throwable) {
            QQBridgeLog.log("callback", "onReturn fail ${e.message}")
        } finally {
            out.recycle()
        }
    }

    companion object {
        private const val DESCRIPTOR = "com.tencent.qqmusic.third.api.contract.IQQMusicApi"
        private const val CALLBACK_DESCRIPTOR =
            "com.tencent.qqmusic.third.api.contract.IQQMusicApiCallback"
        private const val TX_EXECUTE = 1
        private const val TX_EXECUTE_ASYNC = 2
        private const val TX_REGISTER = 3
        private const val TX_UNREGISTER = 4
        private const val TX_CALLBACK_RETURN = 1
        private const val KEY_CODE = "code"
        private const val CODE_OK = 0
        private const val ERR_UNKNOWN = 1
        private const val ERR_BAD_ARGUMENT = 4
    }
}

object QQEventBus {
    private const val EVENT_DESCRIPTOR =
        "com.tencent.qqmusic.third.api.contract.IQQMusicApiEventListener"
    private const val TX_EVENT_ON = 1
    private val listeners = CopyOnWriteArrayList<IBinder>()

    fun register(listener: IBinder?, @Suppress("UNUSED_PARAMETER") events: List<String>?) {
        if (listener != null && listeners.none { it === listener }) listeners.add(listener)
    }

    fun unregister(listener: IBinder?) {
        if (listener != null) listeners.removeAll { it === listener }
    }

    fun pushEvent(name: String) {
        listeners.removeAll { !it.isBinderAlive }
        if (listeners.isEmpty()) return
        var sent = 0
        for (l in listeners) {
            val out = Parcel.obtain()
            try {
                out.writeInterfaceToken(EVENT_DESCRIPTOR)
                out.writeString(name)
                out.writeInt(0) // 空 Bundle，车机只按事件名分支
                l.transact(TX_EVENT_ON, out, null, IBinder.FLAG_ONEWAY)
                sent++
            } catch (_: Throwable) {
            } finally {
                out.recycle()
            }
        }
        QQBridgeLog.log("event", "push $name sent=$sent")
    }
}
