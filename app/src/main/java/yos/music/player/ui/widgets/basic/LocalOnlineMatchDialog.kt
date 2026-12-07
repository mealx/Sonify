package yos.music.player.ui.widgets.basic

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import yos.music.player.code.utils.others.Vibrator
import yos.music.player.data.libraries.MusicLibrary
import yos.music.player.data.libraries.SettingsLibrary
import yos.music.player.data.libraries.YosMediaItem
import yos.music.player.data.repositories.KugouRepository
import yos.music.player.data.repositories.KugouSearchSong
import yos.music.player.data.repositories.LocalOnlineMatchStore
import yos.music.player.ui.widgets.liquid.YosSwitch

/**
 * 播放页手动搜索并绑定在线封面/歌词弹窗（仅对本地歌曲展示）。
 */
@Composable
fun LocalOnlineMatchDialog(
    song: YosMediaItem,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val initialQuery = remember(song.mediaId) { LocalOnlineMatchStore.buildCleanQuery(song) }
    var query by remember(song.mediaId) { mutableStateOf(initialQuery) }
    var loading by remember { mutableStateOf(false) }
    var applying by remember { mutableStateOf(false) }
    var results by remember { mutableStateOf<List<KugouSearchSong>>(emptyList()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    val currentMatch = remember(song.mediaId, LocalOnlineMatchStore.version.intValue) {
        LocalOnlineMatchStore.get(LocalOnlineMatchStore.keyOf(song))
    }

    fun doSearch(q: String) {
        val kw = q.trim()
        if (kw.isEmpty()) return
        scope.launch {
            loading = true
            errorMsg = null
            KugouRepository.searchSongs(kw, page = 1, pageSize = 15).fold(
                onSuccess = { list ->
                    results = list
                    if (list.isEmpty()) errorMsg = "未找到相关结果，可精简关键词重试"
                },
                onFailure = { e ->
                    errorMsg = e.message ?: "搜索失败，请检查网络"
                }
            )
            loading = false
        }
    }

    LaunchedEffect(song.mediaId) {
        if (initialQuery.isNotBlank()) doSearch(initialQuery)
    }

    AlertDialog(
        onDismissRequest = { if (!applying) onDismiss() },
        title = {
            Column {
                Text(text = "在线匹配封面与歌词", fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                if (currentMatch != null) {
                    Text(
                        text = "当前已匹配：${currentMatch.title} - ${currentMatch.author}",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        singleLine = true,
                        placeholder = { Text("输入歌名或歌手", fontSize = 13.sp) },
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(
                        onClick = { doSearch(query) },
                        enabled = !loading && !applying && query.isNotBlank()
                    ) {
                        Text("搜索", fontSize = 13.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 320.dp),
                    contentAlignment = Alignment.Center
                ) {
                    when {
                        loading || applying -> {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(modifier = Modifier.size(28.dp))
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    text = if (applying) "正在同步封面与逐字歌词..." else "搜索中...",
                                    fontSize = 13.sp,
                                    modifier = Modifier.alpha(0.7f)
                                )
                            }
                        }
                        errorMsg != null -> {
                            Text(text = errorMsg.orEmpty(), fontSize = 13.sp, modifier = Modifier.alpha(0.65f))
                        }
                        else -> {
                            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                                items(results, key = { it.hash }) { candidate ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                scope.launch {
                                                    applying = true
                                                    LocalOnlineMatchStore.applyManualMatch(context, song, candidate)
                                                    applying = false
                                                    Toast.makeText(
                                                        context,
                                                        "已匹配：${candidate.name}",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                    onDismiss()
                                                }
                                            }
                                            .padding(vertical = 8.dp, horizontal = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        ShadowImageWithCache(
                                            dataLambda = { candidate.artworkUrl },
                                            contentDescription = null,
                                            modifier = Modifier.size(44.dp),
                                            cornerRadius = 6.dp,
                                            shadowAlpha = 0f,
                                            imageQuality = ImageQuality.LOW
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = candidate.name,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            val durSec = candidate.duration / 1000
                                            val durStr = String.format("%d:%02d", durSec / 60, durSec % 60)
                                            Text(
                                                text = "${candidate.author} · $durStr",
                                                fontSize = 12.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.alpha(0.6f)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (currentMatch != null) {
                TextButton(
                    enabled = !applying,
                    onClick = {
                        LocalOnlineMatchStore.clearManualMatch(song)
                        Toast.makeText(context, "已清除在线匹配，恢复本地原始信息", Toast.LENGTH_SHORT).show()
                        onDismiss()
                    }
                ) {
                    Text("清除匹配")
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !applying, onClick = onDismiss) {
                Text("关闭")
            }
        }
    )
}

/**
 * 资料库本地页：一键批量匹配封面与歌词卡片。
 */
@Composable
fun LocalBatchMatchCard(
    localSongs: List<YosMediaItem>,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val progress = LocalOnlineMatchStore.batchProgress.value
    @Suppress("UNUSED_VARIABLE")
    val matchVer = LocalOnlineMatchStore.version.intValue
    val matchedCount = remember(localSongs, matchVer) {
        localSongs.count { LocalOnlineMatchStore.get(LocalOnlineMatchStore.keyOf(it)) != null }
    }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f))
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "在线匹配封面与逐字歌词",
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Text(
                    text = if (progress.running) {
                        "正在匹配 (${progress.done}/${progress.total})：${progress.currentTitle}"
                    } else {
                        "已匹配 $matchedCount / ${localSongs.size} 首本地歌曲"
                    },
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .alpha(0.68f)
                )
            }
            Spacer(Modifier.width(10.dp))
            if (progress.running) {
                OutlinedButton(
                    onClick = {
                        Vibrator.click(context)
                        LocalOnlineMatchStore.cancelBatchMatch()
                    }
                ) {
                    Text("停止", fontSize = 13.sp)
                }
            } else {
                Button(
                    enabled = localSongs.isNotEmpty(),
                    onClick = {
                        Vibrator.click(context)
                        LocalOnlineMatchStore.startBatchMatch(context, localSongs)
                    }
                ) {
                    Text("一键匹配", fontSize = 13.sp)
                }
            }
        }
        if (progress.running && progress.total > 0) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                progress = { (progress.done.toFloat() / progress.total.toFloat()).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

/**
 * 设置 → 资料库页：本地音乐在线匹配策略开关（自动匹配、优先在线高清封面、优先在线逐字歌词）。
 */
@Composable
fun LocalOnlineMatchSettingsSection(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.42f))
            .padding(horizontal = 16.dp, vertical = 10.dp)
    ) {
        Text(
            text = "本地音乐在线匹配",
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(bottom = 6.dp)
        )
        MatchSettingSwitchRow(
            title = "播放本地歌曲时自动匹配",
            subtitle = "自动联网匹配缺失的封面与 KRC 逐字歌词",
            checked = SettingsLibrary.LocalOnlineAutoMatch,
            onCheckedChange = {
                Vibrator.click(context)
                SettingsLibrary.LocalOnlineAutoMatch = it
            }
        )
        MatchSettingSwitchRow(
            title = "优先使用在线高清封面",
            subtitle = "即使本地音频自带内嵌封面，也优先展示在线匹配的高清封面",
            checked = SettingsLibrary.LocalPreferOnlineCover,
            onCheckedChange = {
                Vibrator.click(context)
                SettingsLibrary.LocalPreferOnlineCover = it
            }
        )
        MatchSettingSwitchRow(
            title = "优先使用在线逐字歌词",
            subtitle = "即使本地已有外挂或内嵌歌词，也优先展示在线 KRC 逐字歌词",
            checked = SettingsLibrary.LocalPreferOnlineLyric,
            onCheckedChange = {
                Vibrator.click(context)
                SettingsLibrary.LocalPreferOnlineLyric = it
            }
        )
        Spacer(Modifier.height(6.dp))
        LocalBatchMatchCard(localSongs = MusicLibrary.songs)
    }
}

@Composable
private fun MatchSettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(text = title, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(text = subtitle, fontSize = 12.sp, modifier = Modifier.alpha(0.62f))
        }
        YosSwitch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
