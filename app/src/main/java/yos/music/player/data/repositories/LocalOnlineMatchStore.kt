package yos.music.player.data.repositories

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.Stable
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import yos.music.player.code.MediaController
import yos.music.player.code.utils.lrc.LyricDiskCache
import yos.music.player.data.libraries.YosMediaItem
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

@Stable
data class LocalOnlineMatchRecord(
    val hash: String,
    val title: String,
    val author: String,
    val coverUrl: String?,
    val durationMs: Long
)

@Stable
data class LocalBatchMatchProgress(
    val running: Boolean = false,
    val done: Int = 0,
    val total: Int = 0,
    val matched: Int = 0,
    val currentTitle: String = ""
)

object LocalOnlineMatchStore {
    private const val MMKV_ID = "local_online_match"
    private const val DURATION_TOLERANCE_MS = 5_000L

    private val store by lazy { runCatching { MMKV.mmkvWithID(MMKV_ID) }.getOrNull() }
    private val cache = ConcurrentHashMap<String, LocalOnlineMatchRecord>()
    private val missCache = ConcurrentHashMap<String, Long>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** Compose 订阅版本号：匹配结果增删时递增，驱动 MusicLibrary.songsCache 自动刷新。 */
    val version = mutableIntStateOf(0)

    /** 批量匹配实时进度（资料库卡片与设置页共用）。 */
    val batchProgress = mutableStateOf(LocalBatchMatchProgress())
    private var batchJob: Job? = null

    fun keyOf(item: YosMediaItem): String? =
        item.mediaId?.takeIf { it.isNotBlank() } ?: item.uri?.toString()?.takeIf { it.isNotBlank() }

    fun get(key: String?): LocalOnlineMatchRecord? {
        if (key.isNullOrBlank()) return null
        cache[key]?.let { return it }
        val raw = runCatching { store?.decodeString(key) }.getOrNull() ?: return null
        val parsed = runCatching {
            val obj = JSONObject(raw)
            val hash = obj.optString("h")
            if (hash.isEmpty()) return null
            LocalOnlineMatchRecord(
                hash = hash,
                title = obj.optString("t"),
                author = obj.optString("a"),
                coverUrl = obj.optString("c").takeIf { it.isNotBlank() },
                durationMs = obj.optLong("d", 0L)
            )
        }.getOrNull() ?: return null
        cache[key] = parsed
        return parsed
    }

    fun put(key: String, record: LocalOnlineMatchRecord) {
        cache[key] = record
        missCache.remove(key)
        runCatching {
            val json = JSONObject()
                .put("h", record.hash)
                .put("t", record.title)
                .put("a", record.author)
                .put("c", record.coverUrl.orEmpty())
                .put("d", record.durationMs)
                .toString()
            store?.encode(key, json)
        }
        bumpVersion()
    }

    fun remove(key: String?) {
        if (key.isNullOrBlank()) return
        cache.remove(key)
        missCache.remove(key)
        runCatching { store?.removeValueForKey(key) }
        bumpVersion()
    }

    fun clearAll() {
        cache.clear()
        missCache.clear()
        runCatching { store?.clearAll() }
        bumpVersion()
    }

    private fun bumpVersion() {
        scope.launch(Dispatchers.Main) {
            version.intValue++
        }
    }

    /** 将已匹配的在线高清封面应用到本地 YosMediaItem（受 preferOnlineCover 开关控制）。 */
    fun applyToItem(item: YosMediaItem, preferOnlineCover: Boolean): YosMediaItem {
        if (item.mediaId?.startsWith("kugou-online-") == true) return item
        val record = get(keyOf(item)) ?: return item
        val onlineCover = record.coverUrl?.takeIf { it.isNotBlank() } ?: return item
        val hasLocalCover = item.thumb != null && item.thumb.toString().isNotBlank()
        if (!preferOnlineCover && hasLocalCover) return item
        val targetUri = Uri.parse(onlineCover)
        return if (item.thumb == targetUri) item else item.copy(thumb = targetUri)
    }

    /** 清洗本地标题/文件名，生成用于酷狗搜索的干净关键词。 */
    fun buildCleanQuery(item: YosMediaItem): String {
        val rawTitle = item.title.orEmpty()
            .substringBeforeLast('.')
            .replace(Regex("^\\d{1,3}[\\.\\-_\\s]+"), "")
            .replace(Regex("[\\[【(（](?:FLAC|MP3|WAV|Hi-?Res|SQ|HQ|无损|伴奏|Live|现场).*?[\\]】)）]", RegexOption.IGNORE_CASE), "")
            .trim()
        val rawArtist = item.artists.orEmpty()
            .takeIf { it.isNotBlank() && !it.equals("<unknown>", ignoreCase = true) && !it.equals("Unknown Artist", ignoreCase = true) }
            .orEmpty()
            .trim()
        return listOf(rawTitle, rawArtist).filter { it.isNotBlank() }.joinToString(" ")
            .ifBlank { item.title.orEmpty().trim() }
    }

    /** 自动匹配单首本地歌曲（含时长容差校验 + 歌词缓存落盘）。 */
    suspend fun matchSongAuto(context: Context, item: YosMediaItem): LocalOnlineMatchRecord? =
        withContext(Dispatchers.IO) {
            val key = keyOf(item) ?: return@withContext null
            get(key)?.let { return@withContext it }
            // 10 分钟内自动匹配失败过的曲目不重复打接口
            val lastMiss = missCache[key]
            if (lastMiss != null && System.currentTimeMillis() - lastMiss < 10 * 60_000L) {
                return@withContext null
            }
            val query = buildCleanQuery(item)
            if (query.isBlank()) return@withContext null
            var candidates = KugouRepository.searchSongs(query, page = 1, pageSize = 10)
                .getOrNull().orEmpty()
            if (candidates.isEmpty() && query.contains(' ')) {
                val titleOnly = query.substringBefore(' ').trim()
                if (titleOnly.isNotEmpty()) {
                    candidates = KugouRepository.searchSongs(titleOnly, page = 1, pageSize = 10)
                        .getOrNull().orEmpty()
                }
            }
            val best = pickBestCandidate(item, candidates)
            if (best == null) {
                missCache[key] = System.currentTimeMillis()
                return@withContext null
            }
            val record = LocalOnlineMatchRecord(
                hash = best.hash,
                title = best.name,
                author = best.author,
                coverUrl = best.artworkUrl,
                durationMs = best.duration
            )
            put(key, record)
            // 顺手预拉并落盘歌词（KRC + LRC + 翻译）
            runCatching {
                if (LyricDiskCache.read(context, best.hash) == null) {
                    MediaController.fetchAndCacheLyrics(best.hash)
                }
            }
            record
        }

    /** 手动选定候选结果：落盘 + 拉歌词 + 热刷新当前播放页。 */
    suspend fun applyManualMatch(
        context: Context,
        item: YosMediaItem,
        candidate: KugouSearchSong
    ) = withContext(Dispatchers.IO) {
        val key = keyOf(item) ?: return@withContext
        val record = LocalOnlineMatchRecord(
            hash = candidate.hash,
            title = candidate.name,
            author = candidate.author,
            coverUrl = candidate.artworkUrl,
            durationMs = candidate.duration
        )
        put(key, record)
        runCatching { MediaController.fetchAndCacheLyrics(candidate.hash) }
        MediaController.refreshLocalMatchedTrack(item.mediaId)
    }

    /** 清除单曲匹配并刷新当前播放页。 */
    fun clearManualMatch(item: YosMediaItem) {
        remove(keyOf(item))
        MediaController.refreshLocalMatchedTrack(item.mediaId)
    }

    private fun pickBestCandidate(
        local: YosMediaItem,
        candidates: List<KugouSearchSong>
    ): KugouSearchSong? {
        if (candidates.isEmpty()) return null
        val localTitle = local.title.orEmpty().lowercase().trim()
        val localArtist = local.artists.orEmpty().lowercase().trim()
        val localDur = local.duration

        val scored = candidates.map { c ->
            val name = c.name.lowercase().trim()
            val author = c.author.lowercase().trim()
            var score = 0
            val titleMatched = localTitle.isNotEmpty() &&
                (name == localTitle || name.contains(localTitle) || localTitle.contains(name))
            if (localTitle.isNotEmpty() && name == localTitle) score += 80
            else if (titleMatched) score += 40
            if (localArtist.isNotEmpty() && !localArtist.contains("unknown")) {
                if (author == localArtist) score += 50
                else if (author.contains(localArtist) || localArtist.contains(author)) score += 25
            }
            if (localDur > 0L && c.duration > 0L) {
                val diff = abs(localDur - c.duration)
                when {
                    diff <= 2_000L -> score += 60
                    diff <= DURATION_TOLERANCE_MS -> score += 35
                    diff > 15_000L -> score -= 40
                }
            }
            if (name.contains("伴奏") || name.contains("dj") || name.contains("remix")) score -= 35
            if (!c.artworkUrl.isNullOrBlank()) score += 5
            Pair(c, score)
        }
        val best = scored.maxByOrNull { it.second } ?: return null
        return if (best.second >= 65) best.first else null
    }

    /** 一键批量匹配全库本地歌曲（跳过已匹配曲目，带限流与取消支持）。 */
    fun startBatchMatch(context: Context, songs: List<YosMediaItem>, forceRematch: Boolean = false) {
        if (batchJob?.isActive == true) return
        val targets = songs.filter { item ->
            item.mediaId?.startsWith("kugou-online-") != true &&
                (forceRematch || get(keyOf(item)) == null)
        }
        if (targets.isEmpty()) {
            batchProgress.value = LocalBatchMatchProgress(
                running = false,
                done = songs.size,
                total = songs.size,
                matched = songs.count { get(keyOf(it)) != null },
                currentTitle = "所有本地歌曲均已匹配"
            )
            return
        }
        val appCtx = context.applicationContext
        batchJob = scope.launch {
            var done = 0
            var matched = 0
            batchProgress.value = LocalBatchMatchProgress(
                running = true,
                done = 0,
                total = targets.size,
                matched = 0,
                currentTitle = targets.first().title.orEmpty()
            )
            try {
                for (song in targets) {
                    batchProgress.value = batchProgress.value.copy(
                        done = done,
                        matched = matched,
                        currentTitle = song.title.orEmpty()
                    )
                    if (forceRematch) remove(keyOf(song))
                    val res = runCatching { matchSongAuto(appCtx, song) }.getOrNull()
                    if (res != null) matched++
                    done++
                    batchProgress.value = batchProgress.value.copy(done = done, matched = matched)
                    // 温和限流，避免触发上游搜索风控
                    delay(280L)
                }
            } catch (_: CancellationException) {
                // 用户主动取消
            } finally {
                batchProgress.value = batchProgress.value.copy(
                    running = false,
                    done = done,
                    matched = matched,
                    currentTitle = "已完成：成功匹配 $matched / $done 首"
                )
            }
        }
    }

    fun cancelBatchMatch() {
        batchJob?.cancel()
        batchJob = null
        batchProgress.value = batchProgress.value.copy(running = false)
    }
}
