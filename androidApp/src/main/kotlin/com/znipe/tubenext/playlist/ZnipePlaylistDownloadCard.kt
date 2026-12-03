@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package com.znipe.tubenext.playlist

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.znipe_all_downloaded
import com.metrolist.shared.generated.resources.znipe_download_all_video
import com.metrolist.shared.generated.resources.znipe_downloading_playlist
import com.metrolist.shared.generated.resources.znipe_playlist_stats_size
import com.metrolist.shared.generated.resources.znipe_playlist_stats_songs
import com.metrolist.shared.generated.resources.znipe_playlist_stats_videos
import com.metrolist.shared.ui.icons.MetrolistIcons
import org.jetbrains.compose.resources.stringResource

@Composable
fun ZnipePlaylistDownloadCard(
    stats: ZnipePlaylistDownloadStats,
    onDownloadAllVideo: () -> Unit,
    modifier: Modifier = Modifier,
) {
    if (stats.totalSongs <= 0) return

    val downloadedSizeText = formatStorageSize(stats.downloadedBytes)
    val totalSizePrefix = if (stats.isTotalEstimated && stats.totalBytes > 0L) "~" else ""
    val totalSizeText = "$totalSizePrefix${formatStorageSize(stats.totalBytes)}"

    Surface(
        modifier =
            modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text =
                            stringResource(
                                Res.string.znipe_playlist_stats_songs,
                                stats.downloadedAudioSongs,
                                stats.totalSongs,
                            ),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = stringResource(Res.string.znipe_playlist_stats_videos, stats.downloadedVideoSongs),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.width(12.dp))
                Text(
                    text = stringResource(Res.string.znipe_playlist_stats_size, downloadedSizeText, totalSizeText),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                )
            }

            LinearProgressIndicator(
                progress = { stats.progress },
                modifier = Modifier.fillMaxWidth().height(6.dp),
            )

            when {
                stats.isDownloading -> {
                    FilledTonalButton(
                        onClick = onDownloadAllVideo,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text =
                                stringResource(
                                    Res.string.znipe_downloading_playlist,
                                    stats.downloadedVideoSongs,
                                    stats.totalSongs,
                                ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                stats.isFullyDownloadedWithVideo -> {
                    FilledTonalButton(
                        onClick = onDownloadAllVideo,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Filled.Check,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(Res.string.znipe_all_downloaded),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                else -> {
                    Button(
                        onClick = onDownloadAllVideo,
                        modifier = Modifier.fillMaxWidth(),
                        shapes = ButtonDefaults.shapes(),
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.Download,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = stringResource(Res.string.znipe_download_all_video),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
