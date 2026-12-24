package com.einsli.airpodsbattery

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.delay
import kotlin.math.max

// ---------- 设计配色（对齐 main.png） ----------
private val NavyTop = Color(0xFF0F172A)
private val NavyBottom = Color(0xFF182232)
private val CardBg = Color(0xFF1E2839)
private val Green = Color(0xFF2BB656)
private val Blue = Color(0xFF2562E9)
private val Purple = Color(0xFF9B32E7)
private val TextPrimary = Color(0xFFF2F5F9)
private val TextSecondary = Color(0xFF9AA7BD)

private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
private const val POPUP_LINGER_MS = 8_000L
private const val LID_IDLE_MS = BLE_FRESH_MS
private const val LID_POPUP_DEBOUNCE_MS = 2_500L

class MainActivity : ComponentActivity() {
    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var permissionRequested = false
    private var active = false
    private val batteryState = mutableStateOf(AirPodsState())
    private val scanningState = mutableStateOf(false)
    private val scanErrorState = mutableStateOf<String?>(null)
    private val aapStatus = mutableStateOf("")
    private val audioConnected = mutableStateOf(false)
    private val readings = BatteryReadings()
    private var profiles: AudioDevices? = null
    private var device: BluetoothDevice? = null
    private var aap: AapClient? = null
    private var retryAt = 0L
    private val lidPopupVisible = mutableStateOf(false)
    private val lidPopupDemo = mutableStateOf(false)
    private var lastLidFrameAt = 0L
    private var lastLidCounter: Int? = null
    private var lastPopupAt = 0L
    private var lastBeaconAddress: String? = null

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!active) return
            if (intent.action == BluetoothAdapter.ACTION_STATE_CHANGED) {
                when (intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1)) {
                    BluetoothAdapter.STATE_ON -> startScan()
                    BluetoothAdapter.STATE_TURNING_OFF, BluetoothAdapter.STATE_OFF -> {
                        stopMonitoring()
                        scanErrorState.value = "请先开启蓝牙"
                    }
                }
                return
            }
            if (intent.action != ACTION_BATTERY_LEVEL_CHANGED) return
            val source = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            refreshConnectionStatus()
            if (source == device) updateSystemLevel(source, intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1))
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (!hasPermissions()) {
                scanErrorState.value = "请授予附近设备或定位权限"
            } else if (active) startScan()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        active = true
        ContextCompat.registerReceiver(
            this, batteryReceiver, IntentFilter(ACTION_BATTERY_LEVEL_CHANGED).apply {
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            },
            "android.permission.BLUETOOTH_PRIVILEGED", null, ContextCompat.RECEIVER_EXPORTED
        )
        startScanOrRequestPermission()
    }

    override fun onPause() {
        active = false
        unregisterReceiver(batteryReceiver)
        stopMonitoring()
        super.onPause()
    }

    private fun stopMonitoring() {
        stopScan()
        profiles?.close()
        profiles = null
        resetConnection()
        readings.clear()
        batteryState.value = AirPodsState()
        lidPopupVisible.value = false
        lastLidFrameAt = 0L
        lastLidCounter = null
        lastBeaconAddress = null
    }

    private val requiredPermissions = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
    } else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasPermissions() = requiredPermissions.all {
        checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScanOrRequestPermission(force: Boolean = false) {
        if (hasPermissions()) {
            if (force && retryAt != Long.MAX_VALUE) retryAt = 0
            startScan()
        } else if (force || !permissionRequested) {
            permissionRequested = true
            permissionLauncher.launch(requiredPermissions)
        }
    }

    private fun resetConnection() {
        aap?.stop()
        aap = null
        audioConnected.value = false
        device = null
        readings.connectedName = null
        aapStatus.value = ""
        readings.aap = null
        readings.system = null
        retryAt = 0L
    }

    @SuppressLint("MissingPermission")
    private fun refreshConnectionStatus() {
        if (!active || !hasPermissions()) return
        val connected = profiles?.airPods().orEmpty()
        val target = connected.firstOrNull { it == device } ?: connected.firstOrNull()
        if (target != device) {
            resetConnection()
            device = target
            readings.connectedName = runCatching { target?.name }.getOrNull()
            audioConnected.value = target != null
            publish()
        }
        if (target == null) return
        // 系统可能没有公开缓存读取方法，广播与 BLE 均可独立工作。
        val cached = runCatching {
            BluetoothDevice::class.java.getMethod("getBatteryLevel").invoke(target) as Int
        }.getOrNull()
        if (cached != null) updateSystemLevel(target, cached)
        if (aap != null || SystemClock.elapsedRealtime() < retryAt) return
        val name = runCatching { target.name }.getOrNull() ?: "AirPods"
        aapStatus.value = "正在连接 AAP"
        Log.i("AirPodsAAP", "Audio connected, requesting battery")
        aap = AapClient(target, onBattery = { state ->
            val first = readings.aap == null
            readings.aap = if (state.hasData) state.copy(name = name, lastSeen = SystemClock.elapsedRealtime()) else null
            aapStatus.value = if (state.hasData) "" else "AAP 暂无读数"
            publish()
            if (first && state.hasData) {
                Log.i("AirPodsAAP", "Battery report received")
                if (SystemClock.elapsedRealtime() - lastPopupAt > LID_IDLE_MS) showLidPopup()
            }
        }, onFailure = { reason, retryable ->
            aap = null
            readings.aap = null
            aapStatus.value = reason
            retryAt = if (retryable) SystemClock.elapsedRealtime() + 60_000 else Long.MAX_VALUE
            Log.i("AirPodsAAP", "$reason, falling back")
            publish()
        }).also { it.start() }
    }

    @SuppressLint("MissingPermission")
    private fun updateSystemLevel(target: BluetoothDevice, level: Int) {
        if (level !in 0..100) return
        readings.system = AirPodsState(
            name = runCatching { target.name }.getOrNull() ?: "AirPods",
            external = level, source = BatterySource.SYSTEM, lastSeen = SystemClock.elapsedRealtime()
        )
        publish()
    }

    private fun publish() {
        val value = readings.current(SystemClock.elapsedRealtime())
        if (value.source != batteryState.value.source) Log.i("AirPodsBattery", "source=${value.source}")
        batteryState.value = value
        if (!value.hasData && !lidPopupDemo.value) lidPopupVisible.value = false
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (!active || !hasPermissions()) return
        val adapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null || !adapter.isEnabled) {
            scanErrorState.value = "请先开启蓝牙"
            return
        }
        if (profiles == null) {
            profiles = AudioDevices(adapter, ::refreshConnectionStatus).also { it.start(this) }
        }
        refreshConnectionStatus()
        // 连续点击“重新扫描”不重复注册，避免 Android 扫描限流。
        callback?.let { existing ->
            if (runCatching { scanner?.flushPendingScanResults(existing) }.isSuccess) return
            stopScan()
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            scanErrorState.value = "此设备不支持 BLE 扫描"
            return
        }
        val listener = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (callback === this) acceptResults(listOf(result))
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                if (callback === this) acceptResults(results)
            }

            override fun onScanFailed(errorCode: Int) {
                if (callback !== this) return
                stopScan()
                scanErrorState.value = "扫描失败（错误码 $errorCode）"
            }
        }
        scanner = leScanner
        callback = listener
        scanErrorState.value = null
        try {
            // 保留小米机型上的批量扫描通道，系统可能自行调整实际回调间隔。
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(1_000).build()
            val filter = ScanFilter.Builder()
                .setManufacturerData(APPLE_MANUFACTURER_ID, byteArrayOf(7, 25)).build()
            leScanner.startScan(listOf(filter), settings, listener)
            scanningState.value = true
            Log.i("AirPodsBattery", "BLE scan started")
        } catch (e: RuntimeException) {
            stopScan()
            scanErrorState.value = "无法启动扫描，请检查蓝牙和附近设备权限"
        }
    }

    private fun acceptResults(results: List<ScanResult>) {
        val now = SystemClock.elapsedRealtime()
        for (result in results) {
            val time = result.timestampNanos / 1_000_000
            if (time !in (now - BLE_FRESH_MS)..now) continue
            val record = result.scanRecord ?: continue
            val reading = parseAdvertisement(record.bytes)
                ?: record.getManufacturerSpecificData(APPLE_MANUFACTURER_ID)?.let(::parseApplePayload)
                ?: continue
            readings.observe(result.device.address, reading, result.rssi, time)
        }
        publish()
        val best = readings.nearest(now) ?: return
        val time = best.state.lastSeen
        if (time <= lastLidFrameAt || !best.state.hasData) return
        val changed = lastBeaconAddress == best.address && lastLidCounter != best.lidCounter
        val reappeared = lastLidFrameAt == 0L || time - lastLidFrameAt > LID_IDLE_MS
        lastBeaconAddress = best.address
        lastLidCounter = best.lidCounter
        lastLidFrameAt = time
        if ((changed || reappeared) && now - lastPopupAt > LID_POPUP_DEBOUNCE_MS) showLidPopup()
    }

    private fun showLidPopup(demo: Boolean = false) {
        lastPopupAt = SystemClock.elapsedRealtime()
        lidPopupDemo.value = demo
        lidPopupVisible.value = true
    }

    private fun previewLidPopup() {
        showLidPopup(demo = !batteryState.value.hasData)
    }

    @SuppressLint("MissingPermission")
    private fun stopScan() {
        val old = callback
        callback = null
        scanningState.value = false
        if (old != null) runCatching { scanner?.stopScan(old) }
        scanner = null
    }

    // ---------------- UI（对齐 main.png 设计稿，适配手机竖屏） ----------------

    @Composable
    private fun App() {
        LaunchedEffect(Unit) {
            while (true) {
                if (active) publish()
                val t = SystemClock.elapsedRealtime()
                if (lidPopupVisible.value && t - maxOf(lastLidFrameAt, lastPopupAt) > POPUP_LINGER_MS) {
                    lidPopupVisible.value = false
                }
                delay(1_000)
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                delay(3_000)
                refreshConnectionStatus()
            }
        }

        val battery = batteryState.value
        val scanning = scanningState.value
        val error = scanErrorState.value
        val connected = audioConnected.value

        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(NavyTop, NavyBottom)))
        ) {
            Column(
                Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .padding(horizontal = 20.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // 顶栏：标题 + 连接状态胶囊
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "AirPods Battery",
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Bold,
                        color = TextPrimary
                    )
                    ConnectionPill(connected = connected, scanning = scanning)
                }

                Spacer(Modifier.height(4.dp))

                // 主卡片：大百分比 + 设备名 + 状态（点按可预览开盖弹窗）
                HeroCard(
                    battery = battery,
                    scanning = scanning,
                    onPreviewPopup = { previewLidPopup() }
                )

                // 三个部件行
                ComponentRow(
                    label = "左耳",
                    percent = battery.left,
                    accent = Blue,
                    status = budStatus(battery.left, battery.leftInEar, battery.leftCharging)
                )
                ComponentRow(
                    label = "右耳",
                    percent = battery.right,
                    accent = Purple,
                    status = budStatus(battery.right, battery.rightInEar, battery.rightCharging)
                )
                ComponentRow(
                    label = "充电盒",
                    percent = battery.case,
                    accent = Green,
                    status = caseStatus(battery.case, battery.caseCharging)
                )

                Spacer(Modifier.weight(1f))

                if (error != null) {
                    Text(
                        error,
                        color = Color(0xFFF87171),
                        fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                } else if (scanning) {
                    Text(
                        if (aapStatus.value.isNotBlank() && battery.source == BatterySource.BLE)
                            "${aapStatus.value}，已切换到 BLE"
                        else if (aapStatus.value.isNotBlank()) aapStatus.value
                        else if (connected) "已连接，持续监听电量变化…"
                        else if (battery.batteryUnknown) "已检测到 ${battery.name}，暂未收到有效电量"
                        else if (battery.hasData) "连接 AirPods 音频后可尝试 AAP 精确读数"
                        else "正在扫描…请打开耳机盒盖子或戴上耳机",
                        color = TextSecondary,
                        fontSize = 13.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally)
                    )
                }

                Button(
                    onClick = { startScanOrRequestPermission(force = true) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Blue)
                ) {
                    Text(
                        if (scanning) "重新扫描" else "扫描 AirPods",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // ---- iPhone 风格「开盖弹窗」 ----
            // 点卡片外的空白处收起（iPhone 上同样是点外面收起）
            if (lidPopupVisible.value) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null
                        ) { lidPopupVisible.value = false }
                )
            }
            // 从屏幕底部弹上来，带一点回弹 —— 对应 iPhone 的 spring 动画
            AnimatedVisibility(
                visible = lidPopupVisible.value,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding(),
                enter = slideInVertically(
                    animationSpec = spring(
                        dampingRatio = 0.78f,
                        stiffness = Spring.StiffnessMediumLow
                    ),
                    initialOffsetY = { it }
                ) + fadeIn(animationSpec = tween(180)),
                exit = slideOutVertically(
                    animationSpec = tween(300, easing = FastOutLinearInEasing),
                    targetOffsetY = { it }
                ) + fadeOut(animationSpec = tween(220))
            ) {
                LidPopupCard(
                    // 手动预览且还没有真实数据时才用演示数据；一旦读到真实电量就自动切换
                    state = if (lidPopupDemo.value && !battery.hasData) PopupDemoState else battery,
                    onDismiss = { lidPopupVisible.value = false },
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)
                )
            }
        }
    }

    @Composable
    private fun ConnectionPill(connected: Boolean, scanning: Boolean) {
        val text = when {
            connected -> "已连接"
            scanning -> "扫描中…"
            else -> "未连接"
        }
        val color = if (connected) Green else TextSecondary
        Box(
            Modifier
                .clip(RoundedCornerShape(50))
                .background(if (connected) Green.copy(alpha = 0.16f) else Color(0xFF2A3648))
                .padding(horizontal = 14.dp, vertical = 6.dp)
        ) {
            Text(text, color = color, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    @Composable
    private fun HeroCard(
        battery: AirPodsState,
        scanning: Boolean,
        onPreviewPopup: () -> Unit,
    ) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .clickable { onPreviewPopup() },
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = CardBg)
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 30.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    battery.overall?.let { "$it%" } ?: "--",
                    fontSize = 76.sp,
                    lineHeight = 84.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
                Text(
                    battery.name.ifBlank { "AirPods" },
                    fontSize = 15.sp,
                    color = TextSecondary
                )
                battery.lastRssi?.let {
                    Text(
                        "信号 $it dBm",
                        fontSize = 11.sp,
                        color = TextSecondary.copy(alpha = 0.7f)
                    )
                }
                Spacer(Modifier.height(12.dp))
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(Color(0x26FFFFFF))
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Text(
                        heroStatus(battery, scanning),
                        fontSize = 12.sp,
                        color = TextSecondary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }
    }

    @Composable
    private fun ComponentRow(label: String, percent: Int?, accent: Color, status: String) {
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(22.dp),
            colors = CardDefaults.cardColors(containerColor = CardBg)
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(accent))
                Spacer(Modifier.width(14.dp))
                Column {
                    Text(
                        label,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = TextPrimary
                    )
                    Text(status, fontSize = 12.sp, color = TextSecondary)
                }
                Spacer(Modifier.weight(1f))
                Text(
                    percent?.let { "$it%" } ?: "--",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    color = TextPrimary
                )
            }
        }
    }

    private fun heroStatus(b: AirPodsState, scanning: Boolean): String = when {
        b.sourceText.isNotEmpty() -> b.sourceText
        scanning -> "正在扫描 AirPods…"
        else -> "未检测到 AirPods"
    }

    private fun budStatus(
        percent: Int?,
        inEar: Boolean,
        charging: Boolean,
    ): String = when {
        percent == null -> "等待数据"
        charging -> "充电中"
        inEar -> "使用中"
        else -> "未在充电"
    }

    private fun caseStatus(percent: Int?, charging: Boolean): String = when {
        percent == null -> "等待数据"
        charging -> "充电中"
        else -> "未在充电"
    }
}

// ==================================================================
//  iPhone 风格「开盖弹窗」
//  结构对齐 iPhone 实测：底部弹出的白色玻璃卡片 → 居中设备名 → 一排产品图
//  （左耳 / 右耳 / 充电盒）→ 每张图下方一条绿色电量条 + 百分比，
//  充电时电量条右侧带一个闪电。点右上角 ✕ 或卡片外空白收起。
// ==================================================================

/** 弹窗配色。iPhone 会跟随系统深浅色，这里同样跟随系统。 */
private class PopupPalette(
    val card: Color,
    val cardEdge: Color,
    val title: Color,
    val secondary: Color,
    val glyphOutline: Color,
    val glyphFill: Color,
    val glyphLow: Color,
    val bolt: Color,
    val badgeBg: Color,
    val badgeFg: Color,
    val closeBg: Color,
    val closeFg: Color,
)

private val PopupLight = PopupPalette(
    card = Color.White,
    cardEdge = Color(0x0F000000),
    title = Color(0xFF000000),
    secondary = Color(0x9B3C3C43),
    glyphOutline = Color(0x5F3C3C43),
    glyphFill = Color(0xFF34C759),
    glyphLow = Color(0xFFFF3B30),
    bolt = Color(0xFF000000),
    badgeBg = Color(0xFF8E8E93),
    badgeFg = Color(0xFFFFFFFF),
    closeBg = Color(0x2C787880),
    closeFg = Color(0xFF8A8A8E),
)

private val PopupDark = PopupPalette(
    card = Color(0xFF1C1C1E),
    cardEdge = Color(0x14FFFFFF),
    title = Color(0xFFFFFFFF),
    secondary = Color(0x9BEBEBF5),
    glyphOutline = Color(0x69EBEBF5),
    glyphFill = Color(0xFF30D158),
    glyphLow = Color(0xFFFF453A),
    bolt = Color(0xFFFFFFFF),
    badgeBg = Color(0xFF636366),
    badgeFg = Color(0xFFFFFFFF),
    closeBg = Color(0x54787880),
    closeFg = Color(0xFFAEAEB2),
)

/** 弹窗尺寸（dp），按 iPhone 实拍比例定。 */
private object PopupDims {
    const val CARD_RADIUS = 40f
    const val PAD_H = 16f
    const val PAD_TOP = 20f
    const val PAD_BOTTOM = 22f
    const val TITLE = 22f
    const val TITLE_GAP = 16f
    const val ART_W = 104f
    const val ART_H = 110f
    const val BUD_H = 84f
    const val ART_GAP = 16f
    const val GLYPH_W = 33f
    const val GLYPH_H = 13.5f
    const val PCT_GAP = 6f
    const val PCT = 14f
    const val BADGE = 14f
}

private enum class PopupArt { BUD_LEFT, BUD_RIGHT, PAIR, CASE, MAX }

private class PopupItem(
    val art: PopupArt,
    val level: Int?,
    val charging: Boolean,
    val badge: String? = null,
)

/** 手动预览用的一组演示数据：没检测到耳机时也能看到完整弹窗。 */
private val PopupDemoState = AirPodsState(
    source = BatterySource.DEMO,
    name = "AirPods Pro 2",
    model = "AirPods Pro 2",
    left = 85,
    right = 72,
    case = 64,
    caseCharging = true,
)

/**
 * 按 iPhone 的规则决定显示哪几列：
 * 左右耳电量和充电状态一致时合并成「一副耳机」一列，否则左右分开；
 * 充电盒单独一列。AirPods Max 没有充电盒，只显示一列。
 */
private fun buildPopupItems(state: AirPodsState, isMax: Boolean): List<PopupItem> {
    if (isMax) {
        val level = state.left ?: state.right ?: state.case ?: state.external
        return listOf(PopupItem(PopupArt.MAX, level, state.leftCharging || state.rightCharging))
    }
    val l = state.left
    val r = state.right
    val c = state.case
    val out = ArrayList<PopupItem>(3)
    if (l == null && r == null && state.external != null) {
        // 系统只提供整体读数时，仍然显示一对耳机和一个百分比。
        out += PopupItem(PopupArt.PAIR, state.external, state.leftCharging || state.rightCharging)
    } else if (l != null && l == r && state.leftCharging == state.rightCharging) {
        out += PopupItem(PopupArt.PAIR, l, state.leftCharging || state.rightCharging)
    } else {
        if (l != null) out += PopupItem(PopupArt.BUD_LEFT, l, state.leftCharging, "L")
        if (r != null) out += PopupItem(PopupArt.BUD_RIGHT, r, state.rightCharging, "R")
    }
    if (c != null) out += PopupItem(PopupArt.CASE, c, state.caseCharging)
    return out
}

// 左右耳共用透明产品图，右耳水平翻转，保证成对显示时大小和角度一致。
private enum class BudArtwork(val bud: Int, val chargingCase: Int) {
    CLASSIC(R.drawable.airpods_classic_bud, R.drawable.airpods_classic_case),
    STANDARD(R.drawable.airpods_bud, R.drawable.airpods_case),
    PRO(R.drawable.airpods_pro_bud, R.drawable.airpods_pro_case),
}

@Composable
private fun Earbud(art: BudArtwork, right: Boolean, modifier: Modifier = Modifier) {
    Image(
        painter = painterResource(art.bud),
        contentDescription = if (right) "右耳" else "左耳",
        modifier = modifier
            .height(PopupDims.BUD_H.dp)
            .graphicsLayer { scaleX = if (right) -1f else 1f },
    )
}

/**
 * iOS 电量条：圆角外壳描边 + 右侧小凸点 + 按比例填充，
 * 电量 ≤ 20% 变红，充电时右侧再画一个闪电（iOS 15.4 之后的样式）。
 */
private fun DrawScope.drawBatteryGlyph(
    x: Float,
    y: Float,
    w: Float,
    h: Float,
    level: Int,
    charging: Boolean,
    pal: PopupPalette,
) {
    val stroke = h * 0.115f
    val nubW = h * 0.20f
    val nubH = h * 0.42f

    // 外壳
    drawRoundRect(
        color = pal.glyphOutline,
        topLeft = Offset(x + stroke / 2f, y + stroke / 2f),
        size = Size(w - stroke, h - stroke),
        cornerRadius = CornerRadius(h * 0.32f),
        style = Stroke(width = stroke),
    )
    // 凸点
    drawRoundRect(
        color = pal.glyphOutline,
        topLeft = Offset(x + w + stroke * 0.45f, y + (h - nubH) / 2f),
        size = Size(nubW, nubH),
        cornerRadius = CornerRadius(nubH * 0.5f),
    )
    // 电量填充
    val inset = stroke * 1.20f
    val track = w - inset * 2f
    val safe = level.coerceIn(0, 100)
    val fillW = track * (safe / 100f)
    if (fillW > 0.3f) {
        drawRoundRect(
            color = if (safe <= 20) pal.glyphLow else pal.glyphFill,
            topLeft = Offset(x + inset, y + inset),
            size = Size(max(fillW, h * 0.34f), h - inset * 2f),
            cornerRadius = CornerRadius(h * 0.26f),
        )
    }
    // 充电闪电
    if (charging) {
        val bH = h * 1.15f
        val bW = h * 0.60f
        val bx = x + w + nubW + stroke * 0.45f + h * 0.16f
        val by = y + (h - bH) / 2f
        drawPath(
            Path().apply {
                moveTo(bx + bW * 0.64f, by)
                lineTo(bx + bW * 0.04f, by + bH * 0.58f)
                lineTo(bx + bW * 0.42f, by + bH * 0.58f)
                lineTo(bx + bW * 0.28f, by + bH)
                lineTo(bx + bW * 0.98f, by + bH * 0.40f)
                lineTo(bx + bW * 0.56f, by + bH * 0.40f)
                lineTo(bx + bW * 0.88f, by)
                close()
            },
            color = pal.bolt,
        )
    }
}

// ---------------- 弹窗 UI ----------------

/** 右上角的 ✕ 关闭按钮。 */
@Composable
private fun CloseGlyph(color: Color, size: Dp) {
    Canvas(Modifier.size(size)) {
        val s = this.size.minDimension
        val sw = s * 0.17f
        drawLine(color, Offset(0f, 0f), Offset(s, s), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(s, 0f), Offset(0f, s), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

/** 一列：产品图 + 电量条 + 百分比。 */
@Composable
private fun PopupItemColumn(
    item: PopupItem,
    art: BudArtwork,
    pal: PopupPalette,
    modifier: Modifier = Modifier,
) {
    val artW = if (item.art == PopupArt.PAIR) 148.dp else PopupDims.ART_W.dp
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(artW, PopupDims.ART_H.dp), contentAlignment = Alignment.Center) {
            when (item.art) {
                PopupArt.CASE -> Image(
                    painterResource(art.chargingCase),
                    contentDescription = "充电盒",
                    modifier = Modifier.size(PopupDims.ART_W.dp, 94.dp),
                )
                PopupArt.MAX -> Image(
                    painterResource(R.drawable.airpods_max),
                    contentDescription = "AirPods Max",
                    modifier = Modifier.fillMaxSize(),
                )
                PopupArt.PAIR -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Earbud(art, right = false, modifier = Modifier.weight(1f))
                    Earbud(art, right = true, modifier = Modifier.weight(1f))
                }
                PopupArt.BUD_LEFT -> Earbud(art, right = false)
                PopupArt.BUD_RIGHT -> Earbud(art, right = true)
            }
            item.badge?.let { badge ->
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .offset(x = if (item.art == PopupArt.BUD_RIGHT) 24.dp else (-24).dp, y = (-8).dp)
                        .size(PopupDims.BADGE.dp)
                        .clip(CircleShape)
                        .background(pal.badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        badge,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        color = pal.badgeFg,
                    )
                }
            }
        }
        Spacer(Modifier.height(PopupDims.ART_GAP.dp))
        BatteryGlyphRow(item, pal)
        Spacer(Modifier.height(PopupDims.PCT_GAP.dp))
        Text(
            item.level?.let { "$it%" } ?: "--",
            fontSize = PopupDims.PCT.sp,
            color = pal.secondary,
        )
    }
}

/** 电量条（含充电闪电）单独一行，宽度随内容自适应并居中。 */
@Composable
private fun BatteryGlyphRow(item: PopupItem, pal: PopupPalette) {
    val gh = PopupDims.GLYPH_H
    val gw = PopupDims.GLYPH_W
    val stroke = gh * 0.115f
    val nub = gh * 0.20f + stroke * 0.45f
    val bolt = if (item.charging) gh * 0.16f + gh * 0.60f else 0f
    val total = gw + nub + bolt
    val canvasH = gh * 1.30f
    Canvas(Modifier.size(total.dp, canvasH.dp)) {
        val hPx = gh.dp.toPx()
        drawBatteryGlyph(
            x = 0f,
            y = (size.height - hPx) / 2f,
            w = gw.dp.toPx(),
            h = hPx,
            level = item.level ?: 0,
            charging = item.charging,
            pal = pal,
        )
    }
}

/**
 * iPhone 开盖电量卡片本体。
 * 跟随系统深浅色，因此浅色系统下就是大家熟悉的白色玻璃卡片。
 */
@Composable
private fun LidPopupCard(
    state: AirPodsState,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val pal = if (isSystemInDarkTheme()) PopupDark else PopupLight
    val model = state.model.ifBlank { state.name }
    val art = when {
        model.contains("Pro", ignoreCase = true) -> BudArtwork.PRO
        model.contains("AirPods 3", true) || model.contains("AirPods 4", true) -> BudArtwork.STANDARD
        else -> BudArtwork.CLASSIC
    }
    val isMax = model.contains("Max", ignoreCase = true)
    val items = buildPopupItems(state, isMax)
    if (items.isEmpty()) return

    // iPhone 的入场：卡片弹上来的同时，内容有一个轻微的“放大落定”
    val pop = remember { Animatable(0.90f) }
    LaunchedEffect(Unit) {
        pop.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = Spring.StiffnessMedium))
    }

    val shape = RoundedCornerShape(PopupDims.CARD_RADIUS.dp)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(elevation = 20.dp, shape = shape, clip = false)
            .clip(shape)
            .background(pal.card)
            .border(0.5.dp, pal.cardEdge, shape)
            // 吃掉落在卡片上的点击，否则会穿透到背后的遮罩、把弹窗关掉
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null
            ) { }
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(
                    start = PopupDims.PAD_H.dp,
                    end = PopupDims.PAD_H.dp,
                    top = PopupDims.PAD_TOP.dp,
                    bottom = PopupDims.PAD_BOTTOM.dp,
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                state.name.ifBlank { state.model.ifBlank { "AirPods" } },
                fontSize = PopupDims.TITLE.sp,
                fontWeight = FontWeight.Bold,
                color = pal.title,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 30.dp),
            )
            Text(state.sourceText, color = pal.secondary, fontSize = 12.sp)
            Spacer(Modifier.height(PopupDims.TITLE_GAP.dp))
            Row(
                Modifier
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = pop.value
                        scaleY = pop.value
                    },
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.Top,
            ) {
                items.forEach { item ->
                    PopupItemColumn(item, art, pal, Modifier.weight(1f, fill = false))
                }
            }
        }
        Box(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 12.dp, end = 12.dp)
                .size(26.dp)
                .clip(CircleShape)
                .background(pal.closeBg)
                .clickable { onDismiss() },
            contentAlignment = Alignment.Center,
        ) {
            CloseGlyph(pal.closeFg, 11.dp)
        }
    }
}
