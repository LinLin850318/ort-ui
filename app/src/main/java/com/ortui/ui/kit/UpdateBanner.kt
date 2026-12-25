// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui.kit

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ortui.BuildConfig
import com.ortui.data.UpdateStore

/**
 * 有新版本时出现在页首的一条提示。
 *
 * 只在"服务端版本号大于当前版本号"时显示；下载走系统浏览器（不走应用内下载，
 * 免得 apk 安装权限和断点续传再各写一套）。忽略状态只记在本次进程里，
 * 下次开应用还会提醒——更新这事宁可多提一次。
 */
@Composable
fun UpdateBanner(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val state by UpdateStore.state.collectAsState()
    var hidden by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { UpdateStore.checkIfStale(BuildConfig.VERSION_CODE) }

    val release = state.release
    if (hidden || release == null || !release.newerThan(BuildConfig.VERSION_CODE)) return

    Panel(modifier) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.Rounded.SystemUpdate,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "有新版本 ${release.versionName}",
                    style = TextStyle(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                )
                Text(
                    "当前 ${BuildConfig.VERSION_NAME}（vc${BuildConfig.VERSION_CODE}）",
                    style = TextStyle(
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                )
            }
            StatusPill(if (release.force) "建议更新" else "可更新", Tone.OK)
        }

        if (release.notes.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                release.notes.take(400),
                style = TextStyle(
                    fontSize = 11.5.sp,
                    lineHeight = 17.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                ),
                maxLines = 6
            )
        }

        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PrimaryButton("下载更新", Modifier.weight(1.2f)) {
                val target = release.downloadUrl.ifBlank { release.releasePage }
                runCatching {
                    context.startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(target))
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                }
            }
            GhostButton("以后再说", Modifier.weight(1f)) { hidden = true }
        }
        if (release.size > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                "包大小约 ${release.size / 1024 / 1024} MB" +
                    if (release.sha256.isNotBlank()) " · 可核对 SHA-256" else "",
                style = TextStyle(fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            )
        }
    }
}

