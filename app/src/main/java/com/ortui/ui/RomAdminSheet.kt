// SPDX-License-Identifier: AGPL-3.0-or-later
package com.ortui.ui

import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.itos.coui.textfield.TextField
import com.ortui.data.MarketAdmin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * The developer's shelf: a long press on the market title asks for the password, and then
 * this form writes one entry — name, vendor, version, size, Android version, tags, text,
 * download link and screenshots — into the config repository. Screenshots are uploaded first
 * and their URLs stored with the entry, so the list every install reads carries its own
 * pictures.
 */
@Composable
fun RomAdminSheet(onClose: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var name by remember { mutableStateOf("") }
    var vendor by remember { mutableStateOf("") }
    var version by remember { mutableStateOf("") }
    var sizeMb by remember { mutableStateOf("") }
    var androidVer by remember { mutableStateOf("") }
    var tags by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    val images = remember { mutableStateListOf<String>() }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(6)
    ) { uris: List<Uri> ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        busy = true
        status = "上传截图…"
        scope.launch {
            val added = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: return@runCatching null
                        // Re-encode to JPEG so a 20 MB PNG does not land in the config repo.
                        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            ?: return@runCatching null
                        val out = java.io.ByteArrayOutputStream()
                        val scaled = if (bitmap.width > 1440) {
                            val h = (bitmap.height * 1440f / bitmap.width).toInt()
                            android.graphics.Bitmap.createScaledBitmap(bitmap, 1440, h, true)
                        } else bitmap
                        scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 86, out)
                        MarketAdmin.uploadImage("shot-${System.currentTimeMillis()}.jpg", out.toByteArray())
                    }.getOrNull()
                }
            }
            images += added
            busy = false
            status = if (added.isEmpty()) "截图上传失败" else "已上传 ${added.size} 张截图"
        }
    }

    Column(
        Modifier
            .fillMaxWidth()
            .background(Color(0xFF0B1220))
            .padding(20.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                "开发者录入",
                style = TextStyle(color = TextMain, fontSize = 22.sp, lineHeight = 30.4.sp, fontWeight = FontWeight.SemiBold)
            )
            ActionButton(text = "关闭", primary = false, modifier = Modifier.size(width = 88.dp, height = 38.dp), onClick = onClose)
        }
        Spacer(Modifier.height(6.dp))
        BasicText(
            "写入 ${MarketAdmin.REPO}/${MarketAdmin.FILE}，截图上传到同仓库 roms/ 目录。",
            style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace)
        )
        Spacer(Modifier.height(14.dp))

        Field("系统名称", name) { name = it }
        Field("厂商", vendor) { vendor = it }
        Field("版本号", version) { version = it }
        Field("大小（MB）", sizeMb) { sizeMb = it }
        Field("Android 版本 / 标签，用逗号分隔", androidVer) { androidVer = it }
        Field("标签（逗号分隔，如 官方,轻量）", tags) { tags = it }
        Field("下载直链", url) { url = it }
        Field("介绍", description, singleLine = false) { description = it }

        Spacer(Modifier.height(6.dp))
        ActionButton(
            text = if (images.isEmpty()) "选择截图（最多 6 张）" else "已上传 ${images.size} 张，继续添加",
            modifier = Modifier.fillMaxWidth(),
            primary = false,
            enabled = !busy,
            onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
        )
        if (images.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            images.forEach { link ->
                BasicText(
                    link,
                    style = TextStyle(color = TextMuted, fontSize = 9.sp, lineHeight = 12.4.sp, fontFamily = FontFamily.Monospace),
                    modifier = Modifier.padding(vertical = 2.dp)
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        ActionButton(
            text = if (busy) "处理中…" else "保存到仓库",
            modifier = Modifier.fillMaxWidth(),
            enabled = !busy && name.isNotBlank() && url.isNotBlank(),
            onClick = {
                busy = true
                status = "保存中…"
                scope.launch {
                    val entry = MarketAdmin.Entry(
                        id = UUID.randomUUID().toString(),
                        name = name.trim(),
                        vendor = vendor.trim(),
                        version = version.trim(),
                        sizeBytes = sizeMb.trim().toLongOrNull()?.times(1024L * 1024L) ?: 0L,
                        android = androidVer.trim(),
                        tags = tags.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() },
                        description = description.trim(),
                        url = url.trim(),
                        images = images.toList()
                    )
                    val result = withContext(Dispatchers.IO) {
                        runCatching { MarketAdmin.save(context, entry) }
                    }
                    busy = false
                    status = result.getOrElse { "失败：" + (it.message ?: "网络错误") }
                    if (result.isSuccess) {
                        name = ""; vendor = ""; version = ""; sizeMb = ""
                        androidVer = ""; tags = ""; description = ""; url = ""
                        images.clear()
                        onSaved()
                    }
                }
            }
        )
        if (status.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            BasicText(
                status,
                style = TextStyle(color = if (status.startsWith("失败")) Color(0xFFFF8A80) else Jade, fontSize = 11.sp, lineHeight = 15.2.sp)
            )
        }
        Spacer(Modifier.height(30.dp))
    }
}

@Composable
private fun Field(label: String, value: String, singleLine: Boolean = true, onChange: (String) -> Unit) {
    BasicText(
        label,
        style = TextStyle(color = TextMuted, fontSize = 10.sp, lineHeight = 13.8.sp, fontFamily = FontFamily.Monospace),
        modifier = Modifier.padding(top = 10.dp, bottom = 4.dp)
    )
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xFF121A26))
            .padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        TextField(
            value = value,
            onValueChange = onChange,
            maxLines = if (singleLine) 1 else 6,
            modifier = Modifier.fillMaxWidth()
        )
    }
}