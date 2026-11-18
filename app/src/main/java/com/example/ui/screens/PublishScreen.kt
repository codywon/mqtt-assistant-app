package com.example.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.CopyAll
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.model.PublishPreset
import com.example.util.MqttTopicUtil
import com.example.ui.theme.OnPrimaryWhite
import com.example.ui.theme.OnSurfaceDark
import com.example.ui.theme.OnSurfaceVariantGray
import com.example.ui.theme.OutlineGray
import com.example.ui.theme.OutlineVariantLight
import com.example.ui.theme.PrimaryBlack
import com.example.ui.theme.SurfaceCanvas
import com.example.ui.theme.SurfaceContainerDefault
import com.example.ui.theme.SurfaceContainerLow
import com.example.ui.theme.SurfaceContainerLowest
import com.example.viewmodel.MqttAssistantViewModel
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

@Composable
fun PublishScreen(
    viewModel: MqttAssistantViewModel,
    modifier: Modifier = Modifier
) {
    val presets by viewModel.publishPresets.collectAsState()
    val searchQuery by viewModel.presetSearchQuery.collectAsState()

    var activeDialogPreset by remember { mutableStateOf<PublishPreset?>(null) }
    var isCreatingNew by remember { mutableStateOf(false) }
    var presetToDelete by remember { mutableStateOf<PublishPreset?>(null) }

    val context = LocalContext.current
    val clipboardManager = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    val filteredPresets = presets.filter {
        searchQuery.isBlank() ||
            it.topic.contains(searchQuery.trim(), ignoreCase = true) ||
            it.payload.contains(searchQuery.trim(), ignoreCase = true) ||
            it.name.contains(searchQuery.trim(), ignoreCase = true)
    }

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(SurfaceCanvas)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Action Row: Search bar + Add Preset button
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Search Input
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(38.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(SurfaceContainerLow.copy(alpha = 0.5f))
                        .border(0.6.dp, SurfaceContainerDefault, RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.Search,
                        contentDescription = null,
                        tint = OutlineGray,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    BasicTextField(
                        value = searchQuery,
                        onValueChange = { viewModel.presetSearchQuery.value = it },
                        modifier = Modifier
                            .weight(1f)
                            .testTag("pub_search_input"),
                        textStyle = TextStyle(fontSize = 13.sp, color = PrimaryBlack),
                        cursorBrush = SolidColor(PrimaryBlack),
                        singleLine = true,
                        decorationBox = { innerTextField ->
                            if (searchQuery.isEmpty()) {
                                Text(
                                    text = "搜索主题 / 名称 / 载荷...",
                                    style = TextStyle(fontSize = 12.sp, color = OutlineGray)
                                )
                            }
                            innerTextField()
                        }
                    )
                    if (searchQuery.isNotEmpty()) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "清除搜索",
                            tint = OutlineGray,
                            modifier = Modifier
                                .size(16.dp)
                                .clickable { viewModel.presetSearchQuery.value = "" }
                        )
                    }
                }

                // Add Preset Button
                Button(
                    onClick = {
                        isCreatingNew = true
                        activeDialogPreset = PublishPreset(
                            id = UUID.randomUUID().toString(),
                            name = "",
                            topic = "",
                            qos = 0,
                            retain = false,
                            payload = ""
                        )
                    },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PrimaryBlack,
                        contentColor = OnPrimaryWhite
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(38.dp)
                        .testTag("publish_add_new_btn")
                ) {
                    Icon(
                        imageVector = Icons.Default.Add,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = "新增配置",
                        style = TextStyle(
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        ),
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }
        }

        // 3. Preset List
        if (filteredPresets.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 40.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (searchQuery.isNotEmpty()) "未匹配到相关发布配置" else "暂无发布预设，点击右上角「新增配置」添加",
                        style = TextStyle(fontSize = 13.sp, color = OutlineGray)
                    )
                }
            }
        } else {
            items(filteredPresets, key = { it.id }) { preset ->
                PublishPresetCard(
                    preset = preset,
                    onDirectSend = { viewModel.directPublishPreset(preset) },
                    onEdit = {
                        isCreatingNew = false
                        activeDialogPreset = preset
                    },
                    onCopyTopic = {
                        clipboardManager.setPrimaryClip(ClipData.newPlainText("MQTT Topic", preset.topic))
                        viewModel.showToast("已复制主题: ${preset.topic}")
                    },
                    onCopy = {
                        clipboardManager.setPrimaryClip(ClipData.newPlainText("MQTT Payload", preset.payload))
                        viewModel.showToast("已复制载荷内容")
                    },
                    onDelete = { presetToDelete = preset }
                )
            }
        }
    }

    // Confirmation Dialog for Safe Deletion (Prevents accidental deletion)
    presetToDelete?.let { target ->
        val displayName = target.name.ifBlank { target.topic }
        AlertDialog(
            onDismissRequest = { presetToDelete = null },
            shape = RoundedCornerShape(16.dp),
            containerColor = SurfaceContainerLowest,
            title = {
                Text(
                    text = "确认删除发布配置？",
                    style = TextStyle(
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = PrimaryBlack
                    )
                )
            },
            text = {
                Text(
                    text = "确定要删除发布配置「$displayName」吗？删除后配置不可恢复。",
                    style = TextStyle(
                        fontSize = 13.5.sp,
                        lineHeight = 20.sp,
                        color = OnSurfaceDark
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deletePreset(target.id)
                        presetToDelete = null
                    },
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = PrimaryBlack,
                        contentColor = OnPrimaryWhite
                    )
                ) {
                    Text("确认删除", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { presetToDelete = null },
                    shape = RoundedCornerShape(8.dp)
                ) {
                    Text("取消", color = OnSurfaceVariantGray)
                }
            }
        )
    }

    // Modal Edit & Quick Send Dialog (Google / Claude / OpenAI Clean Aesthetics)
    activeDialogPreset?.let { preset ->
        PublishConfigModalDialog(
            initialPreset = preset,
            isNew = isCreatingNew,
            onDismiss = { activeDialogPreset = null },
            onSave = { updated ->
                viewModel.saveOrUpdatePreset(updated)
                activeDialogPreset = null
            },
            onDirectPublish = { updated ->
                viewModel.directPublishPreset(updated)
                activeDialogPreset = null
            },
            onDelete = {
                presetToDelete = preset
                activeDialogPreset = null
            }
        )
    }
}

@Composable
private fun PublishPresetCard(
    preset: PublishPreset,
    onDirectSend: () -> Unit,
    onEdit: () -> Unit,
    onCopyTopic: () -> Unit,
    onCopy: () -> Unit,
    onDelete: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = SurfaceContainerLowest),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        border = BorderStroke(0.8.dp, OutlineVariantLight.copy(alpha = 0.7f)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEdit() }
            .testTag("preset_card_${preset.id}")
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Part 1: Topic Header (Click to copy topic name)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .clickable { onCopyTopic() }
            ) {
                Text(
                    text = preset.topic,
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 13.5.sp,
                        fontWeight = FontWeight.Bold,
                        lineHeight = 18.sp,
                        color = PrimaryBlack
                    ),
                    softWrap = true,
                    modifier = Modifier.weight(1f, fill = false)
                )
            }

            // Part 2: Payload Preview (Click to open edit dialog)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(SurfaceContainerLow.copy(alpha = 0.5f))
                    .clickable { onEdit() }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    text = preset.payload.ifBlank { "（空载荷）" }.replace("\n", " ").trim(),
                    style = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Normal,
                        lineHeight = 17.sp,
                        color = if (preset.payload.isBlank()) OutlineGray else PrimaryBlack
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // Part 3: Bottom Row - Left: Remark Name & QoS/Retain badges; Right: Action buttons
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                // Left area: Remark Name and non-default QoS/Retain badges
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f, fill = false)
                ) {
                    if (preset.name.isNotBlank()) {
                        Text(
                            text = preset.name,
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = OnSurfaceDark
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    if (preset.qos > 0) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(SurfaceContainerLow)
                                .padding(horizontal = 5.dp, vertical = 1.5.dp)
                        ) {
                            Text(
                                text = "QoS ${preset.qos}",
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OnSurfaceDark
                                )
                            )
                        }
                    }

                    if (preset.retain) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(SurfaceContainerLow)
                                .padding(horizontal = 5.dp, vertical = 1.5.dp)
                        ) {
                            Text(
                                text = "Retain",
                                style = TextStyle(
                                    fontSize = 9.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OnSurfaceDark
                                )
                            )
                        }
                    }

                    if (preset.isHex) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(SurfaceContainerLow)
                                .padding(horizontal = 5.dp, vertical = 1.5.dp)
                        ) {
                            Text(
                                text = "HEX",
                                style = TextStyle(
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = OnSurfaceDark
                                )
                            )
                        }
                    }
                }

                // Right area: Action buttons (Copy, Duplicate, Edit, Delete, Send)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    IconButton(
                        onClick = onCopy,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.ContentCopy,
                            contentDescription = "复制载荷",
                            tint = OnSurfaceVariantGray,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    IconButton(
                        onClick = onEdit,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Edit,
                            contentDescription = "编辑配置",
                            tint = OnSurfaceVariantGray,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    IconButton(
                        onClick = onDelete,
                        modifier = Modifier.size(28.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Delete,
                            contentDescription = "删除配置",
                            tint = OnSurfaceVariantGray,
                            modifier = Modifier.size(15.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(4.dp))

                    Button(
                        onClick = onDirectSend,
                        shape = RoundedCornerShape(6.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PrimaryBlack,
                            contentColor = OnPrimaryWhite
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier
                            .height(28.dp)
                            .testTag("direct_send_btn_${preset.id}")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(11.dp)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = "发送",
                            style = TextStyle(
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            ),
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }
            }
        }
    }
}

// Dialog: Strictly Monochrome Black/White/Gray - Big Tech Minimalist
@Composable
private fun PublishConfigModalDialog(
    initialPreset: PublishPreset,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (PublishPreset) -> Unit,
    onDirectPublish: (PublishPreset) -> Unit,
    onDelete: () -> Unit = {}
) {
    var topic by remember { mutableStateOf(initialPreset.topic) }
    var name by remember { mutableStateOf(initialPreset.name) }
    var qos by remember { mutableIntStateOf(initialPreset.qos) }
    var retain by remember { mutableStateOf(initialPreset.retain) }
    var payload by remember { mutableStateOf(initialPreset.payload) }
    var isHexMode by remember(initialPreset.id, initialPreset.isHex) { mutableStateOf(initialPreset.isHex) }

    val validation = remember(topic) {
        if (topic.isBlank()) null else MqttTopicUtil.validatePublishTopic(topic.trim())
    }
    val hexAnalysis = remember(payload, isHexMode) {
        if (isHexMode) analyzeHexPayload(payload) else null
    }
    val canSubmit = topic.isNotBlank() && (validation?.isValid != false) && (!isHexMode || hexAnalysis?.isValid != false)

    fun formatPayload() {
        if (isHexMode) {
            val analysis = analyzeHexPayload(payload)
            if (analysis.isValid && analysis.normalizedHex.isNotEmpty()) {
                payload = analysis.normalizedHex
            }
            return
        }
        val current = payload.trim()
        try {
            if (current.startsWith("{") && current.endsWith("}")) {
                val obj = JSONObject(current)
                payload = obj.toString(2).replace("\\/", "/")
            } else if (current.startsWith("[") && current.endsWith("]")) {
                val array = JSONArray(current)
                payload = array.toString(2).replace("\\/", "/")
            }
        } catch (_: Exception) {}
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Card(
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = SurfaceContainerLowest),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .padding(vertical = 16.dp)
        ) {
            Column(
                modifier = Modifier
                    .padding(18.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Header: 标题 + (编辑态删除快捷图标) + 关闭按钮
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (isNew) "新增发布配置" else "编辑发布配置",
                        style = TextStyle(
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = PrimaryBlack
                        )
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (!isNew) {
                            IconButton(
                                onClick = onDelete,
                                modifier = Modifier.size(28.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Delete,
                                    contentDescription = "删除配置",
                                    tint = Color(0xFFDC2626),
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(4.dp))
                        }
                        IconButton(
                            onClick = onDismiss,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "关闭",
                                tint = OutlineGray,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                // 1. 发布主题 (Topic)
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "发布主题 (Topic)",
                            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OnSurfaceDark)
                        )
                        if (validation != null && !validation.isValid) {
                            Text(
                                text = validation.errorMessage ?: "语法错误",
                                style = TextStyle(fontSize = 10.sp, color = Color(0xFFDC2626))
                            )
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(SurfaceContainerLow)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = topic,
                            onValueChange = { topic = it },
                            modifier = Modifier.weight(1f),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.5.sp,
                                color = PrimaryBlack
                            ),
                            singleLine = true,
                            cursorBrush = SolidColor(PrimaryBlack),
                            decorationBox = { innerTextField ->
                                if (topic.isEmpty()) {
                                    Text(
                                        text = "如：device/control/switch",
                                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = OutlineGray)
                                    )
                                }
                                innerTextField()
                            }
                        )
                        if (topic.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Default.Cancel,
                                contentDescription = "清除",
                                tint = OutlineGray,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { topic = "" }
                            )
                        }
                    }
                }

                // 2. 备注名称
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "备注名称",
                        style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OnSurfaceDark)
                    )
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(SurfaceContainerLow)
                            .padding(horizontal = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        BasicTextField(
                            value = name,
                            onValueChange = { name = it },
                            modifier = Modifier.weight(1f),
                            textStyle = TextStyle(
                                fontSize = 12.5.sp,
                                color = PrimaryBlack
                            ),
                            singleLine = true,
                            cursorBrush = SolidColor(PrimaryBlack),
                            decorationBox = { innerTextField ->
                                if (name.isEmpty()) {
                                    Text(
                                        text = "可选，如：开关控制 / 遥测上报",
                                        style = TextStyle(fontSize = 12.sp, color = OutlineGray)
                                    )
                                }
                                innerTextField()
                            }
                        )
                        if (name.isNotEmpty()) {
                            Icon(
                                imageVector = Icons.Default.Cancel,
                                contentDescription = "清除备注",
                                tint = OutlineGray,
                                modifier = Modifier
                                    .size(16.dp)
                                    .clickable { name = "" }
                            )
                        }
                    }
                }

                // 3. QoS 与 Retain 对称行
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    // 服务质量 (QoS)
                    Column(
                        modifier = Modifier.weight(1.3f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "服务质量 (QoS)",
                            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OnSurfaceDark)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(SurfaceContainerLow)
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(0, 1, 2).forEach { q ->
                                val selected = qos == q
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (selected) PrimaryBlack else Color.Transparent)
                                        .clickable { qos = q },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = "QoS $q",
                                        style = TextStyle(
                                            fontSize = 11.5.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) OnPrimaryWhite else OnSurfaceVariantGray,
                                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                                        )
                                    )
                                }
                            }
                        }
                    }

                    // 保留消息 (Retain)
                    Column(
                        modifier = Modifier.weight(0.9f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "保留 (Retain)",
                            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OnSurfaceDark)
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(34.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(SurfaceContainerLow)
                                .padding(3.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            listOf(false to "关", true to "开").forEach { (rVal, rLabel) ->
                                val selected = retain == rVal
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (selected) PrimaryBlack else Color.Transparent)
                                        .clickable { retain = rVal },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        text = rLabel,
                                        style = TextStyle(
                                            fontSize = 11.5.sp,
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            color = if (selected) OnPrimaryWhite else OnSurfaceVariantGray,
                                            platformStyle = PlatformTextStyle(includeFontPadding = false)
                                        )
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. 消息载荷 (Payload)
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "消息载荷",
                                style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = OnSurfaceDark)
                            )
                            Row(
                                modifier = Modifier
                                    .height(24.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(SurfaceContainerLow)
                                    .padding(2.dp)
                                    .testTag("publish_format_toggle"),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                listOf(false to "TEXT", true to "HEX").forEach { (hexFlag, label) ->
                                    val selected = isHexMode == hexFlag
                                    Box(
                                        modifier = Modifier
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(4.dp))
                                            .background(if (selected) PrimaryBlack else Color.Transparent)
                                            .clickable { isHexMode = hexFlag }
                                            .padding(horizontal = 8.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = label,
                                            style = TextStyle(
                                                fontFamily = FontFamily.Monospace,
                                                fontSize = 10.sp,
                                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                                color = if (selected) OnPrimaryWhite else OnSurfaceVariantGray,
                                                platformStyle = PlatformTextStyle(includeFontPadding = false)
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            TextButton(
                                onClick = { formatPayload() },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text("格式化", style = TextStyle(fontSize = 11.sp, color = PrimaryBlack, fontWeight = FontWeight.Bold))
                            }
                            TextButton(
                                onClick = { payload = if (isHexMode) "" else "{}" },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                modifier = Modifier.height(24.dp)
                            ) {
                                Text("清空", style = TextStyle(fontSize = 11.sp, color = OutlineGray))
                            }
                        }
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(125.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .border(
                                width = 0.7.dp,
                                color = if (isHexMode && hexAnalysis?.isValid == false) Color(0xFFDC2626) else SurfaceContainerDefault,
                                shape = RoundedCornerShape(8.dp)
                            )
                            .background(SurfaceContainerLow.copy(alpha = 0.5f))
                            .padding(10.dp)
                    ) {
                        BasicTextField(
                            value = payload,
                            onValueChange = { payload = it },
                            modifier = Modifier.fillMaxSize(),
                            textStyle = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp,
                                lineHeight = 18.sp,
                                color = PrimaryBlack
                            ),
                            cursorBrush = SolidColor(PrimaryBlack),
                            decorationBox = { innerTextField ->
                                if (payload.isEmpty()) {
                                    Text(
                                        text = if (isHexMode) {
                                            "输入十六进制字节，如：AA 55 01 02 0A"
                                        } else {
                                            "输入消息载荷 (支持 JSON、文本或变量宏)"
                                        },
                                        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = OutlineGray)
                                    )
                                }
                                innerTextField()
                            }
                        )
                    }

                    if (isHexMode && hexAnalysis != null) {
                        Text(
                            text = when {
                                !hexAnalysis.isValid -> hexAnalysis.errorMessage ?: "HEX 格式有误"
                                hexAnalysis.byteCount == 0 -> "0 字节 · 请输入十六进制字节流"
                                else -> "有效载荷：${hexAnalysis.byteCount} 字节 (HEX)"
                            },
                            style = TextStyle(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                color = if (!hexAnalysis.isValid) Color(0xFFDC2626) else OnSurfaceVariantGray
                            ),
                            modifier = Modifier.testTag("publish_hex_feedback")
                        )
                    }
                }

                // 5. 底部流线型单行操作栏 (极简、规整、无多层堆叠)
                fun buildTargetPreset(forDuplicate: Boolean = false): PublishPreset {
                    val resolvedPayload = if (isHexMode && hexAnalysis?.isValid == true) {
                        hexAnalysis.normalizedHex
                    } else {
                        payload
                    }
                    val trimmedTopic = topic.trim()
                    val resolvedName = if (forDuplicate) {
                        if (name.isNotBlank()) "$name (副本)" else "${trimmedTopic.substringAfterLast('/')} (副本)"
                    } else {
                        name.ifBlank { trimmedTopic.substringAfterLast('/') }
                    }
                    return initialPreset.copy(
                        id = if (forDuplicate) UUID.randomUUID().toString() else initialPreset.id,
                        name = resolvedName,
                        topic = trimmedTopic,
                        qos = qos,
                        retain = retain,
                        payload = resolvedPayload,
                        isHex = isHexMode
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (!isNew) {
                        OutlinedButton(
                            onClick = { onSave(buildTargetPreset(forDuplicate = true)) },
                            enabled = canSubmit,
                            shape = RoundedCornerShape(8.dp),
                            border = BorderStroke(0.7.dp, OutlineVariantLight),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = PrimaryBlack),
                            modifier = Modifier.height(36.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CopyAll,
                                contentDescription = null,
                                modifier = Modifier.size(13.dp),
                                tint = PrimaryBlack
                            )
                            Spacer(modifier = Modifier.width(3.dp))
                            Text("另存副本", fontSize = 11.5.sp, color = PrimaryBlack, fontWeight = FontWeight.Medium)
                        }
                    }

                    OutlinedButton(
                        onClick = onDismiss,
                        shape = RoundedCornerShape(8.dp),
                        border = BorderStroke(0.7.dp, OutlineVariantLight),
                        modifier = Modifier
                            .weight(1f)
                            .height(36.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) {
                        Text(
                            text = "取消",
                            style = TextStyle(
                                fontSize = 12.sp,
                                color = OnSurfaceVariantGray,
                                fontWeight = FontWeight.Medium
                            )
                        )
                    }

                    Button(
                        onClick = { onSave(buildTargetPreset()) },
                        enabled = canSubmit,
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SurfaceContainerLow,
                            contentColor = PrimaryBlack,
                            disabledContainerColor = SurfaceContainerLow.copy(alpha = 0.5f),
                            disabledContentColor = OutlineGray
                        ),
                        modifier = Modifier
                            .weight(1.1f)
                            .height(36.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) {
                        Text(
                            text = "保存",
                            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        )
                    }

                    Button(
                        onClick = { onDirectPublish(buildTargetPreset()) },
                        enabled = canSubmit,
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = PrimaryBlack,
                            contentColor = OnPrimaryWhite,
                            disabledContainerColor = SurfaceContainerLow.copy(alpha = 0.5f),
                            disabledContentColor = OutlineGray
                        ),
                        modifier = Modifier
                            .weight(1.3f)
                            .height(36.dp),
                        contentPadding = PaddingValues(horizontal = 4.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            tint = if (canSubmit) OnPrimaryWhite else OutlineGray,
                            modifier = Modifier.size(12.dp)
                        )
                        Spacer(modifier = Modifier.width(3.dp))
                        Text(
                            text = "立即发送",
                            style = TextStyle(
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (canSubmit) OnPrimaryWhite else OutlineGray
                            )
                        )
                    }
                }
            }
        }
    }
}

private data class HexPayloadAnalysis(
    val isValid: Boolean,
    val byteCount: Int,
    val normalizedHex: String,
    val errorMessage: String? = null
)

private fun analyzeHexPayload(raw: String): HexPayloadAnalysis {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        return HexPayloadAnalysis(isValid = true, byteCount = 0, normalizedHex = "")
    }
    val tokens = trimmed.split(Regex("[\\s,\\-]+")).filter { it.isNotEmpty() }
    val hexDigits = StringBuilder()
    for (token in tokens) {
        val clean = token.removePrefix("0x").removePrefix("0X")
        if (clean.isEmpty() || !clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return HexPayloadAnalysis(
                isValid = false,
                byteCount = 0,
                normalizedHex = trimmed,
                errorMessage = "HEX 格式有误：仅支持 0-9 / A-F"
            )
        }
        if (clean.length % 2 != 0) {
            return HexPayloadAnalysis(
                isValid = false,
                byteCount = 0,
                normalizedHex = trimmed,
                errorMessage = "HEX 字节长度须为偶数位 (如 AA 55 01)"
            )
        }
        hexDigits.append(clean.uppercase())
    }
    val digits = hexDigits.toString()
    return HexPayloadAnalysis(
        isValid = true,
        byteCount = digits.length / 2,
        normalizedHex = digits.chunked(2).joinToString(" ")
    )
}
