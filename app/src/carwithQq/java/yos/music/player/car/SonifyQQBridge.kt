package yos.music.player.car

import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.Player
import androidx.media3.session.MediaController as Media3Controller
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import yos.music.player.code.MediaController
import yos.music.player.code.YosPlaybackService
import yos.music.player.data.libraries.MusicLibrary
import yos.music.player.data.libraries.YosMediaItem
import yos.music.player.data.repositories.KugouRepository
import yos.music.player.data.repositories.KugouRepository.withPlayableUri
import yos.music.player.data.repositories.KugouSearchSong
import yos.music.player.native.KugouApiService
import java.lang.reflect.Field
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

object SonifyQQBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // 车机容器类型（避开 1 / 101，防止触发 QQ 登录公钥门控）
    private const val FOLDER_LOCAL = 100
    private const val FOLDER_MY_LIST = 5
    private const val FOLDER_RANK = 2
    private const val FOLDER_RECOMMEND = 3
    private const val FOLDER_RADIO = 4

    private const val SONGS_PLAYLIST = 105
    private const val SONGS_RANK = 102
    private const val SONGS_RADIO = 107
    private const val SONGS_LIKED = 201
    private const val SONGS_HISTORY = 202

    private const val ID_LOCAL = "sonify_local"
    private const val ID_PLAYLISTS = "sonify_playlists"
    private const val ID_RECOMMEND = "sonify_recommend"
    private const val ID_RANKS = "sonify_ranks"
    private const val ID_HISTORY = "sonify_history"
    private const val ID_FM = "sonify_fm"
    private const val ID_DAILY = "sonify_daily"
    private const val ID_NEW_SONGS = "sonify_new_songs"
    private const val ID_VIP_REC = "sonify_vip_rec"
    private const val ID_NICHE = "sonify_niche"
    private const val PREFIX_GCID = "gcid:"
    private const val PREFIX_LISTID = "listid:"

    private const val PAGE_SIZE = 100
    private const val MAX_FOLDER_SONGS = 2000
    private const val MAX_QUEUE_SONGS = 1000

    private val pendingVoiceLock = Any()
    private var pendingVoiceKeyword: String? = null

    @Volatile
    private var autoResumedThisConnect = false

    /** 已发给车机的歌曲池（ref -> YosMediaItem）与整栏缓存（folderKey -> List<YosMediaItem>） */
    private val servedItems = ConcurrentHashMap<String, YosMediaItem>()
    private val folderSongCache = LinkedHashMap<String, List<YosMediaItem>>()
    private val servedPages = ArrayList<ServedPage>()

    private data class ServedPage(
        val folderKey: String,
        val ids: List<String>
    )

    // ---------- 1. 冷启动无界面建连 Media3 Controller ----------

    fun warmupControllerAsync(context: Context) {
        scope.launch { ensureControllerReady(context.applicationContext) }
    }

    suspend fun ensureControllerReady(context: Context): Media3Controller? {
        MediaController.mediaControl?.let { return it }
        return withTimeoutOrNull(8_000L) {
            withContext(Dispatchers.Main) {
                MediaController.mediaControl?.let { return@withContext it }
                suspendCancellableCoroutine<Media3Controller?> { cont ->
                    val token = SessionToken(
                        context.applicationContext,
                        ComponentName(context.applicationContext, YosPlaybackService::class.java)
                    )
                    val future = Media3Controller.Builder(context.applicationContext, token).buildAsync()
                    future.addListener({
                        val ctrl = runCatching { future.get() }.getOrNull()
                        if (ctrl != null && MediaController.mediaControl == null) {
                            MediaController.mediaControl = ctrl
                        }
                        if (cont.isActive) cont.resume(MediaController.mediaControl ?: ctrl)
                    }, ContextCompat.getMainExecutor(context.applicationContext))
                }
            }
        }
    }

    // ---------- 2. 浏览树：目录与歌曲分页 ----------

    suspend fun foldersFor(folderId: String, folderType: Int, page: Int): Pair<JSONArray, Boolean> {
        val all = when (folderType) {
            0 -> if (folderId.isEmpty()) rootFolders() else JSONArray()
            FOLDER_MY_LIST, 1, 101 -> myPlaylistFolders()
            FOLDER_RECOMMEND -> recommendFolders()
            FOLDER_RANK -> rankFolders()
            FOLDER_RADIO -> radioFolders()
            else -> when (folderId) {
                ID_PLAYLISTS -> myPlaylistFolders()
                ID_RECOMMEND -> recommendFolders()
                ID_RANKS -> rankFolders()
                else -> JSONArray()
            }
        }
        return paginateJsonArray(all, page)
    }

    private fun rootFolders(): JSONArray = JSONArray().apply {
        // 顶栏四栏（电台 type=4 由 CarWith 自动追加在第五栏）
        put(folderJson(ID_LOCAL, "本地歌曲", FOLDER_LOCAL, "${MusicLibrary.songs.size} 首", "", true))
        put(folderJson(ID_PLAYLISTS, "我的歌单", FOLDER_MY_LIST, "我喜欢与自建歌单", "", false))
        put(folderJson(ID_RECOMMEND, "推荐歌单", FOLDER_RECOMMEND, "猜你喜欢与精选歌单", "", false))
        put(folderJson(ID_RANKS, "排行榜", FOLDER_RANK, "热门榜单", "", false))
    }

    private suspend fun myPlaylistFolders(): JSONArray {
        val out = JSONArray()
        val recent = MusicLibrary.recentlyPlayed
        val recentCover = recent.firstOrNull()?.thumb?.toString().orEmpty()

        val playlists = if (KugouApiService.isLoggedIn()) {
            KugouRepository.getMyPlaylists(page = 1, pageSize = 100).getOrNull().orEmpty()
        } else {
            emptyList()
        }
        val liked = playlists.firstOrNull { it.isDef == 2 }
        if (liked != null) {
            val likedId = PREFIX_LISTID + liked.listid.ifEmpty { liked.gid }
            val sub = if (liked.songCount > 0) "${liked.songCount} 首" else ""
            out.put(folderJson(likedId, "我喜欢", SONGS_LIKED, sub, liked.coverUrl, true))
        }
        out.put(folderJson(ID_HISTORY, "最近播放", SONGS_HISTORY, "${recent.size} 首", recentCover, true))

        for (p in playlists) {
            if (p.isDef == 1 || p.isDef == 2) continue
            val id = if (p.isCollectedPlaylist && p.sourceGid.isNotBlank()) {
                PREFIX_GCID + p.sourceGid
            } else {
                PREFIX_LISTID + p.listid.ifEmpty { p.gid }
            }
            val title = p.name.ifBlank { "未命名歌单" }
            val sub = if (p.songCount > 0) "${p.songCount} 首" else ""
            out.put(folderJson(id, title, SONGS_PLAYLIST, sub, p.coverUrl, true))
        }
        return out
    }

    private suspend fun recommendFolders(): JSONArray {
        val out = JSONArray()
        out.put(folderJson(ID_FM, "猜你喜欢", SONGS_PLAYLIST, "私人 FM", "", true))
        out.put(folderJson(ID_DAILY, "大家都在听", SONGS_PLAYLIST, "每日推荐", "", true))
        val playlists = KugouRepository.getRecommendPlaylists(page = 1).getOrNull().orEmpty()
        for (p in playlists) {
            val sub = p.songCount?.takeIf { it > 0 }?.let { "$it 首" } ?: p.intro.orEmpty()
            out.put(folderJson(PREFIX_GCID + p.globalCollectionId, p.name, SONGS_PLAYLIST, sub, p.artworkUrl, true))
        }
        out.put(folderJson(ID_NEW_SONGS, "新歌速递", SONGS_PLAYLIST, "最新发行", "", true))
        return out
    }

    private suspend fun rankFolders(): JSONArray {
        val out = JSONArray()
        val ranks = KugouRepository.getRankList().getOrNull().orEmpty()
        for (r in ranks) {
            val sub = if (r.songCount > 0) "${r.songCount} 首" else "榜单"
            out.put(folderJson(r.rankId, r.name, SONGS_RANK, sub, r.coverUrl, true))
        }
        return out
    }

    /** 车机第 5 栏「电台」(type=4)：映射到 Sonify 现有的精选场景流 */
    private fun radioFolders(): JSONArray = JSONArray().apply {
        put(folderJson(ID_FM, "私人 FM", SONGS_RADIO, "按口味持续推荐", "", true))
        put(folderJson(ID_DAILY, "每日推荐", SONGS_RADIO, "今日专属歌单", "", true))
        put(folderJson(ID_VIP_REC, "VIP 专属推荐", SONGS_RADIO, "精选推荐流", "", true))
        put(folderJson(ID_NICHE, "小众宝藏佳作", SONGS_RADIO, "发现好声音", "", true))
    }

    suspend fun songPage(folderId: String, folderType: Int, page: Int): Pair<JSONArray, Boolean> {
        val folderKey = "$folderType|$folderId"
        val items = if (page > 0) {
            synchronized(folderSongCache) { folderSongCache[folderKey] } ?: loadFolderItems(folderId, folderType)
        } else {
            loadFolderItems(folderId, folderType).also { list ->
                synchronized(folderSongCache) {
                    if (folderSongCache.size >= 12) {
                        folderSongCache.keys.firstOrNull()?.let { folderSongCache.remove(it) }
                    }
                    folderSongCache[folderKey] = list
                }
            }
        }.take(MAX_FOLDER_SONGS)

        val from = page.coerceAtLeast(0) * PAGE_SIZE
        if (from >= items.size) return Pair(JSONArray(), false)
        val to = minOf(from + PAGE_SIZE, items.size)
        val out = JSONArray()
        val pageIds = ArrayList<String>(to - from)
        for (i in from until to) {
            val item = items[i]
            val json = yosItemToQQSongJson(item) ?: continue
            val refId = json.optString("id")
            servedItems[refId] = item
            out.put(json)
            pageIds.add(refId)
        }
        synchronized(servedPages) {
            servedPages.add(ServedPage(folderKey, pageIds))
            while (servedPages.size > 32) servedPages.removeAt(0)
        }
        val hasMore = to < items.size
        QQBridgeLog.log("songs", "folder=$folderId type=$folderType page=$page out=${out.length()} total=${items.size}")
        return Pair(out, hasMore)
    }

    private suspend fun loadFolderItems(folderId: String, folderType: Int): List<YosMediaItem> {
        return when {
            folderType == FOLDER_LOCAL || folderId == ID_LOCAL -> MusicLibrary.songs
            folderType == SONGS_HISTORY || folderId == ID_HISTORY -> MusicLibrary.recentlyPlayed
            folderId == ID_FM ->
                KugouRepository.getPersonalFmSongs().getOrNull().orEmpty().map { KugouRepository.toQueueMediaItem(it) }
            folderId == ID_DAILY ->
                KugouRepository.getEverydayRecommendSongs().getOrNull().orEmpty().map { KugouRepository.toQueueMediaItem(it) }
            folderId == ID_NEW_SONGS -> {
                val out = mutableListOf<YosMediaItem>()
                for (p in 1..4) {
                    val batch = KugouRepository.getTopSongs(page = p).getOrNull().orEmpty()
                    if (batch.isEmpty()) break
                    out.addAll(batch.map { KugouRepository.toQueueMediaItem(it) })
                    if (batch.size < 30 || out.size >= 100) break
                }
                out
            }
            folderId == ID_VIP_REC ->
                KugouRepository.getVipRecommendSongs().getOrNull().orEmpty().map { KugouRepository.toQueueMediaItem(it) }
            folderId == ID_NICHE ->
                KugouRepository.getNicheTreasureSongs().getOrNull().orEmpty().map { KugouRepository.toQueueMediaItem(it) }
            folderType == SONGS_RANK ->
                KugouRepository.getRankSongs(folderId).getOrNull().orEmpty().map { KugouRepository.toQueueMediaItem(it) }
            folderId.startsWith(PREFIX_GCID) -> {
                val gcid = folderId.removePrefix(PREFIX_GCID)
                KugouRepository.getPlaylistSongsByGcid(gcid).getOrNull().orEmpty()
                    .map { KugouRepository.toQueueMediaItem(it) }
            }
            folderId.startsWith(PREFIX_LISTID) -> {
                val listid = folderId.removePrefix(PREFIX_LISTID)
                KugouRepository.getPlaylistSongs(listid).getOrNull().orEmpty()
                    .map { KugouRepository.toQueueMediaItem(it) }
            }
            else -> emptyList()
        }
    }

    // ---------- 3. 当前曲与播放队列（QPlay 面板数据源） ----------

    fun currentSongJson(): JSONObject? = MediaController.musicPlaying.value?.let { yosItemToQQSongJson(it) }

    fun queuePage(page: Int): Pair<JSONArray, Boolean> {
        val queue = MediaController.playingMusicList.value.orEmpty().take(MAX_QUEUE_SONGS)
        val from = page.coerceAtLeast(0) * PAGE_SIZE
        if (from >= queue.size) return Pair(JSONArray(), false)
        val to = minOf(from + PAGE_SIZE, queue.size)
        val out = JSONArray()
        for (i in from until to) {
            val item = queue[i]
            val json = yosItemToQQSongJson(item) ?: continue
            servedItems[json.optString("id")] = item
            out.put(json)
        }
        return Pair(out, to < queue.size)
    }

    // ---------- 4. 车机点歌、小爱语音搜歌与冷启动续播 ----------

    fun playFromCarSelection(context: Context, refs: List<String>, tappedIndex: Int): Boolean {
        val tappedRef = refs.getOrNull(tappedIndex).orEmpty()
        if (tappedRef.isEmpty()) return false

        val expanded = expandFolderQueue(refs, tappedRef)
        val targetAndQueue: Pair<YosMediaItem, List<YosMediaItem>> = expanded ?: run {
            val resolvedList = refs.mapNotNull { servedItems[it] }
            val target = servedItems[tappedRef] ?: return false
            target to (if (resolvedList.isNotEmpty()) resolvedList else listOf(target))
        }

        CarWithDisconnectGuard.onUserExplicitPlay()
        scope.launch {
            ensureControllerReady(context)
            val (target, queue) = targetAndQueue
            val fm = (expanded != null && target.mediaId != null && queue === synchronized(folderSongCache) {
                folderSongCache["$SONGS_PLAYLIST|$ID_FM"] ?: folderSongCache["$SONGS_RADIO|$ID_FM"]
            })
            MediaController.prepare(
                music = target.withPlayableUri(),
                thisMusicList = queue.map { it.withPlayableUri() },
                play = true,
                fmQueue = fm
            )
            QQBridgeLog.log("play", "车机点歌成功 title=${target.title} queue=${queue.size}")
        }
        return true
    }

    private fun expandFolderQueue(refs: List<String>, tappedRef: String): Pair<YosMediaItem, List<YosMediaItem>>? {
        if (refs.size < 2) return null
        val page = synchronized(servedPages) {
            servedPages.lastOrNull { it.ids == refs }
        } ?: return null
        val fullList = synchronized(folderSongCache) { folderSongCache[page.folderKey] } ?: return null
        val target = fullList.firstOrNull { refIdOf(it) == tappedRef } ?: return null
        return target to fullList
    }

    fun playByKeyword(context: Context, rawKeyword: String) {
        val keyword = rawKeyword.trim()
        if (keyword.isEmpty()) return
        CarWithDisconnectGuard.onUserExplicitPlay()
        // 若冷启动控制器尚未建连，先暂存，交由 YosBasicApplication 恢复链优先消费，防止被历史队列覆盖
        val shouldStash = synchronized(pendingVoiceLock) {
            if (MediaController.mediaControl == null) {
                pendingVoiceKeyword = keyword
                true
            } else {
                pendingVoiceKeyword = null
                false
            }
        }
        if (shouldStash) {
            QQBridgeLog.log("voice", "冷启动暂存语音关键词，待控制器就绪优先起播: $keyword")
            return
        }
        scope.launch { executeVoiceKeyword(context.applicationContext, keyword) }
    }

    suspend fun consumePendingVoicePlay(context: Context): Boolean {
        val kw = synchronized(pendingVoiceLock) {
            val k = pendingVoiceKeyword
            pendingVoiceKeyword = null
            k
        } ?: return false
        QQBridgeLog.log("voice", "冷启动优先消费语音点歌，跳过历史恢复: $kw")
        executeVoiceKeyword(context.applicationContext, kw)
        return true
    }

    private suspend fun executeVoiceKeyword(context: Context, keyword: String) {
        if (!KugouApiService.isLoggedIn()) {
            QQBridgeLog.log("voice", "未登录跳过点歌 keyword=$keyword")
            QQBridgeLog.toast("请先在 Sonify 内登录酷狗账号")
            return
        }
        ensureControllerReady(context)
        var songs = KugouRepository.searchSongs(keyword, page = 1, pageSize = 15).getOrNull().orEmpty()
        if (songs.isEmpty() && keyword.contains(' ')) {
            val titleOnly = keyword.substringBefore(' ').trim()
            if (titleOnly.isNotEmpty()) {
                songs = KugouRepository.searchSongs(titleOnly, page = 1, pageSize = 15).getOrNull().orEmpty()
            }
        }
        if (songs.isEmpty()) {
            QQBridgeLog.log("voice", "搜索无结果 keyword=$keyword")
            QQBridgeLog.toast("未搜到「$keyword」")
            return
        }
        val best = pickBestMatch(songs, keyword)
        val queue = songs.map { KugouRepository.toQueueMediaItem(it) }
        val target = queue.firstOrNull { it.mediaId == "kugou-online-${best.hash.lowercase()}" } ?: queue.first()
        MediaController.prepare(music = target, thisMusicList = queue, play = true)
        QQBridgeLog.log("voice", "语音点歌成功 keyword=$keyword → ${best.name} - ${best.author}")
    }

    fun onPlaybackRestored(context: Context) {
        if (CarWithState.isConnected) {
            tryAutoResume(context, "冷恢复")
        }
    }

    fun onCarWithConnected(context: Context) {
        tryAutoResume(context, "热连接")
    }

    fun onCarWithDisconnected() {
        autoResumedThisConnect = false
    }

    private fun tryAutoResume(context: Context, tag: String) {
        if (autoResumedThisConnect) return
        autoResumedThisConnect = true
        scope.launch {
            val ctrl = ensureControllerReady(context) ?: return@launch
            withContext(Dispatchers.Main) {
                if (!ctrl.isPlaying && ctrl.mediaItemCount > 0) {
                    CarWithDisconnectGuard.onUserExplicitPlay()
                    if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                    ctrl.play()
                    QQBridgeLog.log("autoplay", "CarWith $tag 自动续播")
                }
            }
        }
    }

    private fun pickBestMatch(songs: List<KugouSearchSong>, keyword: String): KugouSearchSong {
        val tokens = keyword.lowercase().split(Regex("\\s+")).filter { it.isNotBlank() }
        return songs.maxByOrNull { s ->
            val name = s.name.lowercase()
            val author = s.author.lowercase()
            var score = 0
            if (name == keyword.lowercase()) score += 100
            if (tokens.isNotEmpty() && name == tokens.first()) score += 60
            for (t in tokens) {
                if (name.contains(t)) score += 20
                if (author.contains(t)) score += 15
            }
            if (name.contains("伴奏") || name.contains("dj") || name.contains("live")) score -= 25
            score
        } ?: songs.first()
    }

    // ---------- 5. 语音播控与模式切换 ----------

    fun controlPlay(context: Context) {
        CarWithDisconnectGuard.onUserExplicitPlay()
        scope.launch {
            val ctrl = ensureControllerReady(context) ?: return@launch
            withContext(Dispatchers.Main) {
                if (ctrl.playbackState == Player.STATE_IDLE) ctrl.prepare()
                ctrl.play()
            }
        }
    }

    fun controlPause() {
        runOnMain { MediaController.mediaControl?.pause() }
    }

    fun controlNext() {
        CarWithDisconnectGuard.onUserExplicitPlay()
        MediaController.userSkipNext()
    }

    fun controlPrevious() {
        CarWithDisconnectGuard.onUserExplicitPlay()
        MediaController.userSkipPrevious()
    }

    fun setPlayModeSequential(context: Context) = applyMode(context, shuffle = false, repeat = Player.REPEAT_MODE_ALL)
    fun setPlayModeSingle(context: Context) = applyMode(context, shuffle = false, repeat = Player.REPEAT_MODE_ONE)
    fun setPlayModeShuffle(context: Context) = applyMode(context, shuffle = true, repeat = Player.REPEAT_MODE_OFF)

    private fun applyMode(context: Context, shuffle: Boolean, repeat: Int) {
        scope.launch {
            val ctrl = ensureControllerReady(context) ?: return@launch
            withContext(Dispatchers.Main) {
                ctrl.shuffleModeEnabled = shuffle
                ctrl.repeatMode = repeat
            }
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block()
        else scope.launch(Dispatchers.Main) { block() }
    }

    // ---------- 6. JSON 序列化工具 ----------

    private fun refIdOf(item: YosMediaItem): String {
        val id = item.mediaId?.takeIf { it.isNotBlank() } ?: item.uri?.toString().orEmpty()
        return id.removePrefix("kugou-online-")
    }

    private fun yosItemToQQSongJson(item: YosMediaItem): JSONObject? {
        val resolved = yos.music.player.data.repositories.LocalOnlineMatchStore.applyToItem(
            item,
            preferOnlineCover = yos.music.player.data.libraries.SettingsLibrary.LocalPreferOnlineCover
        )
        val ref = refIdOf(resolved)
        val title = resolved.title?.trim().orEmpty()
        if (ref.isEmpty() || title.isEmpty()) return null
        return JSONObject().apply {
            put("id", ref)
            put("mid", ref)
            put("title", title)
            put("type", 0)
            put("duration", resolved.duration)
            put("genre", "")
            put("isAudition", false)
            put("isOrigin", true)
            put("singer", JSONObject().apply {
                put("id", 0L)
                put("mid", "")
                put("title", resolved.artists.orEmpty())
            })
            put("album", JSONObject().apply {
                put("id", 0L)
                put("mid", "")
                put("title", resolved.album.orEmpty())
                put("coverUri", resolved.thumb?.toString().orEmpty())
            })
        }
    }

    private fun folderJson(
        id: String, title: String, type: Int, subTitle: String, picUrl: String, isSongFolder: Boolean
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("mainTitle", title)
        put("subTitle", subTitle)
        put("picUrl", picUrl)
        put("type", type)
        put("isSongFolder", isSongFolder)
    }

    private fun paginateJsonArray(all: JSONArray, page: Int): Pair<JSONArray, Boolean> {
        val from = page.coerceAtLeast(0) * PAGE_SIZE
        if (from >= all.length()) return Pair(JSONArray(), false)
        val to = minOf(from + PAGE_SIZE, all.length())
        val out = JSONArray()
        for (i in from until to) out.put(all.opt(i))
        return Pair(out, to < all.length())
    }
}

/**
 * CarWith 适配：在 Media3 把元数据交给 legacy `MediaSessionCompat` 之前做两件事。
 *
 * 1. **屏蔽 `setQueue`**（QPlay castType=2 铁律）：否则 CarWith 会清空 QPlay Binder 的
 *    播放列表，导致面板点歌失效。
 * 2. **摘除 `MEDIA_URI`**（专辑图修复，见《专辑图修复复盘》方案 B）：
 *    CarWith 车机端播放页的封面提取函数 `ab.c.d(MediaMetadataCompat)` 读的是
 *    `MediaDescriptionCompat.getMediaUri()`（= `METADATA_KEY_MEDIA_URI`），**不是**
 *    `DISPLAY_ICON_URI`。Sonify 的 MEDIA_URI 是 `kugou://song/<hash>` 占位协议，
 *    车机 Glide 拿它必败 → 播放页大图空白。
 *    把 MEDIA_URI 从发布出去的兼容元数据里删掉，CarWith 会自动回落到
 *    `DISPLAY_ICON_URI`（https / 400px 酷狗封面）→ 封面原生显示。
 *    这正是 fix27「h33 摘除 MEDIA_URI」在源码层的等价实现。
 *
 * 实现方式：反射拿到 `MediaSessionCompat.mImpl`（Media3 1.4.0 vendored legacy 层的
 * 字段名是 `mImpl`，旧代码写的 `impl` 拿不到 → 之前这段从未生效），用动态代理包一层：
 *   - `setQueue` → 空操作
 *   - `setMetadata(MediaMetadataCompat)` → 拷贝 Bundle、删掉 MEDIA_URI 键、重建实例后再转发
 *   - 其余方法原样转发
 */
object QPlayLegacyQueueBlocker {
    private const val KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI"

    @Volatile
    private var stripLogged = false

    @Volatile
    private var noKeyLogged = false

    private fun findField(startClass: Class<*>, fieldName: String): Field? {
        var cur: Class<*>? = startClass
        while (cur != null) {
            runCatching { return cur.getDeclaredField(fieldName).apply { isAccessible = true } }
            cur = cur.superclass
        }
        return null
    }

    /**
     * 从 `MediaMetadataCompat` 的 Bundle 里摘掉 `MEDIA_URI`，返回新的同类型实例；
     * 没有该键就原样返回（零侵入）。
     *
     * 注意：`getBundle()` 必须是**编译期类型引用**（compat.bundle），不能写成
     * `getMethod("getBundle")` —— 发布包经过 R8，`getBundle` 这类公开方法名会被重命名，
     * 按名字反射会静默失效，表现又是「代理装上了但没摘掉 MEDIA_URI」。
     * 构造器不会被重命名，而且 Builder.build() 内部就在用 `MediaMetadataCompat(Bundle)`，
     * R8 不会把它裁掉，所以这里反射新建一份是安全的（另有 proguard keep 兜底）。
     */
    private fun stripMediaUri(metadata: Any?): Any? {
        if (metadata == null) return null
        val compat = metadata as? androidx.media3.session.legacy.MediaMetadataCompat
            ?: return metadata
        return runCatching {
            val bundle = compat.bundle
            if (!bundle.containsKey(KEY_MEDIA_URI)) {
                if (!noKeyLogged) {
                    noKeyLogged = true
                    QQBridgeLog.log("session", "legacy setMetadata: bundle 里没有 MEDIA_URI（keys=${bundle.keySet().size}）")
                }
                return metadata
            }
            val copy = Bundle(bundle)
            copy.remove(KEY_MEDIA_URI)
            val ctor = compat.javaClass.getDeclaredConstructor(Bundle::class.java)
            ctor.isAccessible = true
            ctor.newInstance(copy)
        }.getOrElse { e ->
            QQBridgeLog.log(
                "session",
                "legacy stripMediaUri 失败: ${e.javaClass.simpleName}: ${e.message}"
            )
            metadata
        }
    }

    fun install(session: MediaSession) {
        runCatching {
            val sessionImpl = findField(session.javaClass, "impl")?.get(session)
                ?: run { QQBridgeLog.log("session", "legacy 代理未挂: MediaSession.impl=null"); return }
            val legacyStub = findField(sessionImpl.javaClass, "sessionLegacyStub")?.get(sessionImpl)
                ?: run { QQBridgeLog.log("session", "legacy 代理未挂: sessionLegacyStub=null"); return }
            val sessionCompat = findField(legacyStub.javaClass, "sessionCompat")?.get(legacyStub)
                ?: run { QQBridgeLog.log("session", "legacy 代理未挂: sessionCompat=null"); return }
            // Media3 1.4.0 的 vendored MediaSessionCompat 字段名是 mImpl（不是 impl）。
            // R8 会重命名没有 keep 的字段：先按名找，再按类型兜底，不依赖名字。
            val compatImplField = findField(sessionCompat.javaClass, "mImpl")
                ?: findField(sessionCompat.javaClass, "impl")
                ?: sessionCompat.javaClass.declaredFields.firstOrNull {
                    it.type.name.endsWith("MediaSessionCompat\$MediaSessionImpl") ||
                        it.type.simpleName == "MediaSessionImpl"
                }?.apply { isAccessible = true }
                ?: run {
                    QQBridgeLog.log(
                        "session",
                        "legacy 代理未挂: 找不到 MediaSessionImpl 字段, fields=" +
                            sessionCompat.javaClass.declaredFields.joinToString { it.name + ":" + it.type.simpleName }
                    )
                    return
                }
            val realImpl = compatImplField.get(sessionCompat)
                ?: run { QQBridgeLog.log("session", "legacy 代理未挂: mImpl=null"); return }
            val iface = compatImplField.type
            if (!iface.isInterface) {
                QQBridgeLog.log("session", "legacy 代理未挂: field type 不是接口: ${iface.name}")
                return
            }

            val proxy = Proxy.newProxyInstance(iface.classLoader, arrayOf(iface)) { _, method, args ->
                try {
                    // 关键：MediaSessionImpl 是包私有的嵌套接口，从我们的包反射调用它的方法
                    // 默认会 IllegalAccessException；必须显式 setAccessible(true)。
                    // 少了这一步，代理一旦装上就会让 setMetadata/setPlaybackState 全部抛异常，
                    // 会话元数据发不出去 —— 实车表现就是「连上车机又没有封面了」。
                    method.isAccessible = true
                    when {
                        method.name == "setQueue" -> null
                        method.name == "setMetadata" && args != null && args.size == 1 -> {
                            val original = args[0]
                            val stripped = stripMediaUri(original)
                            val changed = original != null && stripped !== original
                            if (changed && !stripLogged) {
                                stripLogged = true
                                QQBridgeLog.log("session", "legacy setMetadata: MEDIA_URI 已摘除")
                            }
                            method.invoke(realImpl, stripped)
                        }
                        else -> if (args == null) method.invoke(realImpl) else method.invoke(realImpl, *args)
                    }
                } catch (t: java.lang.reflect.InvocationTargetException) {
                    val cause = t.targetException ?: t
                    QQBridgeLog.log(
                        "session",
                        "legacy ${method.name} 抛异常: ${cause.javaClass.simpleName}: ${cause.message}"
                    )
                    throw cause
                } catch (t: Throwable) {
                    QQBridgeLog.log(
                        "session",
                        "legacy ${method.name} 代理失败: ${t.javaClass.simpleName}: ${t.message}"
                    )
                    throw t
                }
            }
            compatImplField.set(sessionCompat, proxy)
            QQBridgeLog.log(
                "session",
                "CarWith legacy 代理已生效（setQueue 屏蔽 + setMetadata 摘除 MEDIA_URI）"
            )
        }.onFailure { e ->
            QQBridgeLog.log("session", "CarWith legacy 代理挂载失败: ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}
