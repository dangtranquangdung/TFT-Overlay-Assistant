package com.tftoverlay.assistant

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.tftoverlay.assistant.ai.LocalLlamaEngine
import com.tftoverlay.assistant.data.SettingsStore
import com.tftoverlay.assistant.model.AiMode
import com.tftoverlay.assistant.service.OverlayService
import com.tftoverlay.assistant.ui.theme.TftOverlayTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settingsStore = SettingsStore(this)

        setContent {
            TftOverlayTheme {
                TftAssistantHomeScreen(settingsStore = settingsStore)
            }
        }
    }
}

@Composable
private fun TftAssistantHomeScreen(settingsStore: SettingsStore) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val uiScope = rememberCoroutineScope()

    val serviceRunning by OverlayService.isRunning.collectAsState()
    val modelState by LocalLlamaEngine.modelState.collectAsState()

    var hasOverlayPermission by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    var hasNotificationPermission by remember { mutableStateOf(checkNotificationPermission(context)) }
    var hasAudioPermission by remember { mutableStateOf(checkAudioPermission(context)) }
    var hasStoragePermission by remember { mutableStateOf(checkStoragePermission(context)) }

    var settings by remember { mutableStateOf(settingsStore.load()) }
    var tempText by remember { mutableStateOf(settings.temperature.toString()) }
    var maxTokensText by remember { mutableStateOf(settings.maxTokens.toString()) }
    var latencyThresholdText by remember { mutableStateOf(settings.latencyAlertMs.toString()) }
    var isImportingModel by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf("Sẵn sàng thiết lập TFT Overlay Offline (llama.cpp arm64-v8a).") }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasOverlayPermission = Settings.canDrawOverlays(context)
                hasNotificationPermission = checkNotificationPermission(context)
                hasAudioPermission = checkAudioPermission(context)
                hasStoragePermission = checkStoragePermission(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasNotificationPermission = granted
        statusMessage = if (granted) {
            "Đã cấp quyền thông báo nền."
        } else {
            "Cần quyền thông báo để hiển thị trạng thái Foreground Service."
        }
    }

    val audioLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasAudioPermission = granted
        statusMessage = if (granted) {
            "Đã cấp quyền Micro cho tính năng đọc câu hỏi Hỏi đáp nhanh."
        } else {
            "Chưa cấp quyền Micro (bạn vẫn có thể nhập câu hỏi bằng bàn phím)."
        }
    }

    val legacyStorageLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasStoragePermission = granted
        statusMessage = if (granted) {
            "Đã cấp quyền đọc bộ nhớ để mở trực tiếp file .gguf trong Download."
        } else {
            "Chưa cấp quyền bộ nhớ — ứng dụng sẽ tự sao chép file .gguf qua SAF vào bộ nhớ nội bộ."
        }
    }

    // Trình chọn file SAF cho file .gguf (ưu tiên trỏ thẳng Download nếu đọc được, nếu không tự copy sang filesDir/models)
    val ggufPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        uiScope.launch {
            isImportingModel = true
            statusMessage = "Đang xử lý file model .gguf..."
            val resolved = resolveOrCopyGgufUri(context, uri)
            isImportingModel = false

            resolved.onSuccess { realPath ->
                val updated = settings.copy(
                    aiMode = AiMode.LOCAL_LLAMA,
                    localModelPath = realPath,
                    localModel = File(realPath).name
                )
                settings = updated
                settingsStore.save(updated)
                statusMessage = "Đã chọn model: $realPath. Đang nạp vào LocalLlamaEngine..."

                val loadResult = LocalLlamaEngine.loadModel(
                    modelPath = realPath,
                    nThreads = updated.sanitizedCpuThreads(),
                    nCtx = updated.sanitizedContextSize()
                )
                loadResult.onSuccess { loaded ->
                    statusMessage = "Đã nạp thành công ${loaded.modelName} (${loaded.nThreads} luồng CPU)."
                }.onFailure { err ->
                    statusMessage = "Lỗi nạp model: ${err.message}"
                }
            }.onFailure { err ->
                statusMessage = "Không thể mở file .gguf: ${err.message}"
            }
        }
    }

    val mediaProjectionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            settingsStore.save(settings)
            OverlayService.start(context, result.resultCode, result.data!!)
            statusMessage = if (settings.autoLaunchTft) {
                "Đã bật bóng nổi ngang & tự động chuyển sang game TFT Mobile..."
            } else {
                "Đã bật bóng nổi TFT Overlay ngang. Bạn có thể mở game TFT Mobile ngay."
            }
        } else {
            statusMessage = "Bạn đã hủy quyền chụp màn hình (MediaProjection)."
        }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Image(
                    painter = painterResource(id = R.drawable.avatar_coach),
                    contentDescription = "Avatar TFT AI Coach",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(CircleShape)
                        .border(2.dp, Color(0xFF38BDF8), CircleShape)
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "TFT Overlay Assistant",
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = LocalLlamaEngine.ENGINE_WATERMARK,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                        color = Color(0xFF7DD3FC)
                    )
                }
            }
            Text(
                text = "Chạy trực tiếp llama.cpp C++/JNI 100% offline trên arm64-v8a (không cần mạng hay Termux), tích hợp ML Kit OCR, PlanValidator và Hỏi đáp TFT Set 19.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            // Section 1: Permissions
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "1. Quyền hệ thống & Bộ nhớ (.gguf)",
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Hiển thị trên ứng dụng khác", fontWeight = FontWeight.Medium)
                            Text(
                                text = if (hasOverlayPermission) "Đã cấp quyền" else "Bắt buộc (SYSTEM_ALERT_WINDOW)",
                                fontSize = 12.sp,
                                color = if (hasOverlayPermission) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                            )
                        }
                        if (!hasOverlayPermission) {
                            OutlinedButton(onClick = {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                                context.startActivity(intent)
                            }) {
                                Text("Cấp quyền")
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Đọc file .gguf từ thư mục Download", fontWeight = FontWeight.Medium)
                            Text(
                                text = if (hasStoragePermission) {
                                    "Đã cấp quyền (trỏ trực tiếp không cần sao chép)"
                                } else {
                                    "Tùy chọn (nếu không cấp sẽ tự copy qua SAF)"
                                },
                                fontSize = 12.sp,
                                color = if (hasStoragePermission) Color(0xFF4ADE80) else Color(0xFF94A3B8)
                            )
                        }
                        if (!hasStoragePermission) {
                            OutlinedButton(onClick = {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                    val intent = Intent(
                                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                    context.startActivity(intent)
                                } else {
                                    legacyStorageLauncher.launch(Manifest.permission.READ_EXTERNAL_STORAGE)
                                }
                            }) {
                                Text("Cấp quyền")
                            }
                        }
                    }

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("Thông báo Foreground Service", fontWeight = FontWeight.Medium)
                                Text(
                                    text = if (hasNotificationPermission) "Đã cấp quyền" else "Cần cho Android 13+",
                                    fontSize = 12.sp,
                                    color = if (hasNotificationPermission) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                                )
                            }
                            if (!hasNotificationPermission) {
                                OutlinedButton(onClick = {
                                    notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                }) {
                                    Text("Cho phép")
                                }
                            }
                        }
                    }

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Micro hỏi đáp giọng nói", fontWeight = FontWeight.Medium)
                            Text(
                                text = if (hasAudioPermission) "Đã cấp quyền" else "Tùy chọn (RECORD_AUDIO)",
                                fontSize = 12.sp,
                                color = if (hasAudioPermission) Color(0xFF4ADE80) else Color(0xFF94A3B8)
                            )
                        }
                        if (!hasAudioPermission) {
                            OutlinedButton(onClick = {
                                audioLauncher.launch(Manifest.permission.RECORD_AUDIO)
                            }) {
                                Text("Cấp quyền")
                            }
                        }
                    }
                }
            }

            // Section 2: Native Offline llama.cpp Model Manager & AI Settings
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                shape = RoundedCornerShape(12.dp)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "2. Engine AI & Model Offline (.gguf)",
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = settings.aiMode == AiMode.LOCAL_LLAMA,
                            onClick = { settings = settings.copy(aiMode = AiMode.LOCAL_LLAMA) },
                            label = { Text("Native llama.cpp (Offline)") }
                        )
                        FilterChip(
                            selected = settings.aiMode == AiMode.CLOUD_GEMINI,
                            onClick = { settings = settings.copy(aiMode = AiMode.CLOUD_GEMINI) },
                            label = { Text("Gemini Cloud") }
                        )
                    }

                    if (settings.aiMode == AiMode.LOCAL_LLAMA) {
                        // Trạng thái model native đã nạp hay chưa
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (modelState.isLoaded) Color(0xFF052E16) else Color(0xFF1E293B)
                            ),
                            border = BorderStroke(
                                1.dp,
                                if (modelState.isLoaded) Color(0xFF22C55E) else Color(0xFF475569)
                            ),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    if (modelState.isLoading || isImportingModel) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(16.dp),
                                            strokeWidth = 2.dp
                                        )
                                    }
                                    Text(
                                        text = when {
                                            isImportingModel -> "Đang đọc / sao chép file .gguf..."
                                            modelState.isLoading -> "Đang nạp model vào RAM..."
                                            modelState.isLoaded -> "ĐÃ NẠP MODEL: ${modelState.modelName}"
                                            else -> "CHƯA NẠP MODEL GGUF"
                                        },
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                        color = if (modelState.isLoaded) Color(0xFF86EFAC) else Color(0xFFFDE68A)
                                    )
                                }
                                Text(
                                    text = modelState.statusMessage,
                                    fontSize = 11.sp,
                                    color = Color(0xFFCBD5E1)
                                )
                                modelState.lastTokensPerSecond?.let { speed ->
                                    Text(
                                        text = String.format(
                                            java.util.Locale.US,
                                            "Tốc độ đo gần nhất: %.1f tok/s (%d luồng, n_ctx=%d)",
                                            speed,
                                            modelState.nThreads,
                                            modelState.nCtx
                                        ),
                                        fontSize = 11.sp,
                                        fontFamily = FontFamily.Monospace,
                                        color = Color(0xFF38BDF8)
                                    )
                                }
                            }
                        }

                        // Nút chọn file model .gguf
                        Button(
                            onClick = { ggufPickerLauncher.launch(arrayOf("*/*")) },
                            enabled = !isImportingModel && !modelState.isLoading,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.secondary,
                                contentColor = MaterialTheme.colorScheme.onSecondary
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = "Chọn file Model (.gguf)",
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        OutlinedTextField(
                            value = settings.localModelPath,
                            onValueChange = { settings = settings.copy(localModelPath = it) },
                            label = { Text("Đường dẫn thực file .gguf") },
                            placeholder = { Text("/storage/emulated/0/Download/tft-qwen3-0.6b-q8_0.gguf") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )

                        // Thanh chỉnh số luồng CPU (n_threads, mặc định 4)
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "Số luồng CPU (n_threads)",
                                    fontWeight = FontWeight.Medium,
                                    fontSize = 13.sp
                                )
                                Text(
                                    text = "${settings.sanitizedCpuThreads()} luồng",
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                            Slider(
                                value = settings.sanitizedCpuThreads().toFloat(),
                                onValueChange = { value ->
                                    settings = settings.copy(cpuThreads = value.roundToInt().coerceIn(1, 8))
                                },
                                valueRange = 1f..8f,
                                steps = 6
                            )
                            Text(
                                text = "Khuyến nghị 4 luồng trên chip ARM64 để đạt tốc độ cao mà không gây giật game TFT.",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedButton(
                                onClick = {
                                    settingsStore.save(settings)
                                    uiScope.launch {
                                        val res = LocalLlamaEngine.loadModel(
                                            modelPath = settings.localModelPath,
                                            nThreads = settings.sanitizedCpuThreads(),
                                            nCtx = settings.sanitizedContextSize()
                                        )
                                        statusMessage = res.fold(
                                            onSuccess = { "Đã nạp model ${it.modelName} (${it.nThreads} luồng)." },
                                            onFailure = { "Lỗi nạp model: ${it.message}" }
                                        )
                                    }
                                },
                                enabled = !modelState.isLoading && !isImportingModel,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text(if (modelState.isLoaded) "Nạp lại Model" else "Nạp Model vào RAM")
                            }

                            OutlinedButton(
                                onClick = {
                                    uiScope.launch {
                                        LocalLlamaEngine.freeModel()
                                        statusMessage = "Đã gọi nativeFreeModel() giải phóng RAM."
                                    }
                                },
                                enabled = modelState.isLoaded && !modelState.isLoading,
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("Giải phóng RAM")
                            }
                        }
                    } else {
                        OutlinedTextField(
                            value = settings.geminiApiKey,
                            onValueChange = { settings = settings.copy(geminiApiKey = it) },
                            label = { Text("Gemini API Key") },
                            placeholder = { Text("AIza...") },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = settings.geminiModel,
                            onValueChange = { settings = settings.copy(geminiModel = it) },
                            label = { Text("Gemini Model") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    OutlinedTextField(
                        value = settings.lockedUnitsCsv,
                        onValueChange = { settings = settings.copy(lockedUnitsCsv = it) },
                        label = { Text("Khóa tướng (Locked carry/holder)") },
                        placeholder = { Text("Vd: Corki, Illaoi") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    Text(
                        text = "Tối ưu hiệu năng & ngân sách token",
                        fontWeight = FontWeight.Medium,
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = tempText,
                            onValueChange = { value ->
                                tempText = value
                                value.toFloatOrNull()?.let { settings = settings.copy(temperature = it) }
                            },
                            label = { Text("Temperature") },
                            placeholder = { Text("0.2") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedTextField(
                            value = maxTokensText,
                            onValueChange = { value ->
                                maxTokensText = value
                                value.toIntOrNull()?.let { settings = settings.copy(maxTokens = it) }
                            },
                            label = { Text("max_tokens") },
                            placeholder = { Text("260") },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    OutlinedTextField(
                        value = latencyThresholdText,
                        onValueChange = { value ->
                            latencyThresholdText = value
                            value.toLongOrNull()?.let { settings = settings.copy(latencyAlertMs = it) }
                        },
                        label = { Text("Ngưỡng cảnh báo độ trễ (ms)") },
                        placeholder = { Text("3000") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text(
                        text = "Tự động hạ max_tokens cho chế độ gọn: Economy (<=72), Augment Pick (<=96), Item Holder (<=110).",
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Giảm độ trễ tối đa (Giữ nguyên hiệu năng)", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(
                                text = "Tái sử dụng KV-Cache Prefix, OCR song song & dừng sớm sau JSON } (giữ đủ <think> & T=0.2)",
                                fontSize = 11.sp,
                                color = Color(0xFF38BDF8)
                            )
                        }
                        Switch(
                            checked = settings.ultraLowLatencyMode,
                            onCheckedChange = { settings = settings.copy(ultraLowLatencyMode = it) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Tự động chuyển sang game TFT Mobile", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(
                                text = "Tự mở thẳng ĐTCL (VNG / Riot) ngay khi khởi chạy bóng nổi",
                                fontSize = 11.sp,
                                color = Color(0xFF4ADE80)
                            )
                        }
                        Switch(
                            checked = settings.autoLaunchTft,
                            onCheckedChange = { settings = settings.copy(autoLaunchTft = it) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Tự động phân tích mỗi khi sang vòng mới", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(
                                text = "Tự đọc Stage, tự gợi ý bài nên chơi, đi chợ lấy gì & con nào cần roll",
                                fontSize = 11.sp,
                                color = Color(0xFF38BDF8)
                            )
                        }
                        Switch(
                            checked = settings.autoAnalyzeOnNewRound,
                            onCheckedChange = { settings = settings.copy(autoAnalyzeOnNewRound = it) }
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Hiển thị khối <think> mặc định", fontWeight = FontWeight.Medium, fontSize = 13.sp)
                            Text(
                                text = "Tắt để AI xuất JSON siêu tốc (~1.5-2.8s); bật nếu muốn đọc suy luận dài",
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.showThinkingBlock,
                            onCheckedChange = { settings = settings.copy(showThinkingBlock = it) }
                        )
                    }

                    OutlinedButton(
                        onClick = {
                            val sanitized = settings.copy(
                                cpuThreads = settings.sanitizedCpuThreads(),
                                temperature = settings.sanitizedTemperature(),
                                maxTokens = settings.sanitizedMaxTokens(),
                                latencyAlertMs = settings.sanitizedLatencyAlertMs()
                            )
                            settings = sanitized
                            tempText = sanitized.temperature.toString()
                            maxTokensText = sanitized.maxTokens.toString()
                            latencyThresholdText = sanitized.latencyAlertMs.toString()
                            settingsStore.save(sanitized)
                            statusMessage =
                                "Đã lưu ${sanitized.aiMode.label} (threads=${sanitized.cpuThreads}, temp=${sanitized.temperature}, max_tokens=${sanitized.maxTokens})."
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Lưu cấu hình")
                    }
                }
            }

            // Section 3: Primary Service Action
            if (!serviceRunning) {
                Button(
                    onClick = {
                        if (!hasOverlayPermission) {
                            statusMessage = "Vui lòng cấp quyền Hiển thị trên ứng dụng khác trước."
                            return@Button
                        }
                        settingsStore.save(settings)
                        val projectionManager =
                            context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        val captureIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                            projectionManager.createScreenCaptureIntent(
                                MediaProjectionConfig.createConfigForDefaultDisplay()
                            )
                        } else {
                            projectionManager.createScreenCaptureIntent()
                        }
                        mediaProjectionLauncher.launch(captureIntent)
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.primary,
                        contentColor = MaterialTheme.colorScheme.onPrimary
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Text(
                        text = if (settings.autoLaunchTft) {
                            "Khởi chạy Overlay & Mở game TFT"
                        } else {
                            "Khởi chạy TFT Overlay"
                        },
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                Button(
                    onClick = {
                        OverlayService.stop(context)
                        statusMessage = "Đã tắt bóng nổi TFT Overlay và gọi nativeFreeModel()."
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = Color.White
                    ),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                ) {
                    Text(
                        text = "Dừng TFT Overlay",
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Text(
                text = statusMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Text(
                text = "Build & Signed by ${LocalLlamaEngine.ENGINE_WATERMARK}",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                fontSize = 11.sp,
                color = Color(0xFFF59E0B)
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

private fun checkNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

private fun checkAudioPermission(context: Context): Boolean {
    return ContextCompat.checkSelfPermission(
        context,
        Manifest.permission.RECORD_AUDIO
    ) == PackageManager.PERMISSION_GRANTED
}

private fun checkStoragePermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * Ưu tiên trỏ thẳng tới đường dẫn thực trong /storage/emulated/0/Download/... (zero-copy)
 * nếu có quyền đọc trực tiếp; ngược lại tự động sao chép an toàn qua SAF vào filesDir/models/.
 */
private suspend fun resolveOrCopyGgufUri(context: Context, uri: Uri): Result<String> =
    withContext(Dispatchers.IO) {
        runCatching {
            val directPath = tryResolveDirectStoragePath(context, uri)
            if (directPath != null) {
                val directFile = File(directPath)
                if (directFile.exists() && directFile.canRead()) {
                    return@runCatching directFile.absolutePath
                }
            }

            val fileName = queryDisplayName(context, uri)
                ?.takeIf { it.isNotBlank() }
                ?: "tft-qwen3-0.6b-q8_0.gguf"

            // Kiểm tra sẵn thư mục Download theo tên file nếu người dùng đã cấp quyền đọc bộ nhớ
            val downloadCandidate = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                fileName
            )
            if (downloadCandidate.exists() && downloadCandidate.canRead()) {
                return@runCatching downloadCandidate.absolutePath
            }

            // Fallback Scoped Storage: sao chép bằng stream buffer sang bộ nhớ nội bộ của app
            val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
            val targetFile = File(modelsDir, fileName)
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(targetFile).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            } ?: throw IllegalStateException("Không thể mở luồng đọc từ Uri: $uri")

            targetFile.absolutePath
        }
    }

private fun tryResolveDirectStoragePath(context: Context, uri: Uri): String? {
    if ("file".equals(uri.scheme, ignoreCase = true)) {
        return uri.path
    }
    if (!DocumentsContract.isDocumentUri(context, uri)) {
        return null
    }
    val docId = DocumentsContract.getDocumentId(uri)
    if (uri.authority == "com.android.externalstorage.documents") {
        val parts = docId.split(":")
        if (parts.size == 2 && parts[0].equals("primary", ignoreCase = true)) {
            return File(Environment.getExternalStorageDirectory(), parts[1]).absolutePath
        }
    }
    if (uri.authority == "com.android.providers.downloads.documents" && docId.startsWith("raw:")) {
        return docId.removePrefix("raw:")
    }
    return null
}

private fun queryDisplayName(context: Context, uri: Uri): String? {
    return context.contentResolver.query(
        uri,
        arrayOf(OpenableColumns.DISPLAY_NAME),
        null,
        null,
        null
    )?.use { cursor ->
        if (cursor.moveToFirst()) {
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0) cursor.getString(idx) else null
        } else {
            null
        }
    }
}
