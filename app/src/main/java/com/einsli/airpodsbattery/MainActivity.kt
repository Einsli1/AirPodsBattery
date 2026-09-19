package com.einsli.airpodsbattery

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanRecord
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.abs
import java.util.UUID

// ---------- 设计配色（对齐 main.png） ----------
private val NavyTop = Color(0xFF0F172A)
private val NavyBottom = Color(0xFF182232)
private val CardBg = Color(0xFF1E2839)
private val Green = Color(0xFF2BB656)
private val Blue = Color(0xFF2562E9)
private val Purple = Color(0xFF9B32E7)
private val TextPrimary = Color(0xFFF2F5F9)
private val TextSecondary = Color(0xFF9AA7BD)

private const val APPLE_MANUFACTURER_ID = 0x004C
private val BATTERY_SERVICE_UUID = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb")
private val BATTERY_LEVEL_UUID = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb")
// 系统隐藏 API 的广播常量，直接用 AOSP 字符串
private const val ACTION_BATTERY_LEVEL_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED"
private const val EXTRA_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL"
private const val FRESH_MS = 60_000L // 多久没有收到广播就算“断开”（系统电量广播间隔较大，放宽到 60s）
private const val BEACON_WINDOW_MS = 10_000L   // 最强信标窗口
private const val RSSI_THRESHOLD = -90          // 只排除纯噪声（< -90 基本不可用）；距离稍远、放口袋里的耳机不应被过滤
private const val STABLE_COUNT = 1           // 连续几条一致的广播才更新显示（去抖；AirPods 开盖广播密集，1 条即可响应）
private const val CHANGE_TOLERANCE = 2       // 电量相差不超过 2% 视为“没变化”

data class AirPodsState(
    val name: String = "",
    val left: Int? = null,
    val right: Int? = null,
    val case: Int? = null,
    val leftInEar: Boolean = false,
    val rightInEar: Boolean = false,
    val leftCharging: Boolean = false,
    val rightCharging: Boolean = false,
    val caseCharging: Boolean = false,
    val lastSeen: Long = 0L,
    val gattSource: Boolean = false, // true = 电量来自 GATT 电池服务（权威数据）
    val external: Int? = null,       // 系统广播的整体电量（仅作兜底）
    val batteryUnknown: Boolean = false, // 收到 Apple 电量广播但电量已加密/未知（新固件）
    val lastRssi: Int? = null,           // 最近一次有效广播的信号强度（诊断用）
) {
    val hasData: Boolean get() = left != null || right != null || case != null || external != null
    // 设计稿中主百分比 = 左耳数值（与 Apple 小组件一致）
    val overall: Int? get() = left ?: right ?: case ?: external
    fun isFresh(now: Long): Boolean =
        hasData && now - lastSeen < if (gattSource) 30_000L else FRESH_MS
}

/** 一条靠近配对广播（按信号强度竞争） */
private data class BeaconHit(
    val address: String,
    val rssi: Int,
    val record: ScanRecord,
    val deviceName: String?,
    val time: Long,
)

private data class ParsedPayload(
    val model: String,
    val left: Int?,
    val right: Int?,
    val case: Int?,
    val leftInEar: Boolean,
    val rightInEar: Boolean,
    val leftCharging: Boolean,
    val rightCharging: Boolean,
    val caseCharging: Boolean,
    val batteryUnknown: Boolean = false,
)

/** nibble(0..10) -> 百分比；0x0F = 未知；0..10 对应 0..100%（每 10% 一档，取区间中值） */
private fun nibbleToPercent(n: Int): Int? = when (n) {
    10 -> 100
    in 0..9 -> n * 10 + 5   // 每档代表 10% 区间，取中值（与 Apple / MaterialPods 显示一致）
    else -> null
}

/**
 * 解析 Apple “靠近配对”广播（proximity pairing）—— 这是所有 AirPods 型号通用的
 * 电量广播格式（参考 GreenPods / PodsCompanion 开源实现）：
 *
 *   0       类型，固定 0x07
 *   1       剩余长度，固定 0x19 (25)
 *   2       前缀/保留
 *   3..4    型号 ID，大端（0x1420/0x2420 = Pro 2，0x2720 = Pro 3）
 *   5       状态位：0x20=主耳机是左耳，0x02=主耳机佩戴中，0x08=副耳机佩戴中，
 *           0x10=有一只入盒，0x04=两只都在盒里
 *   6       左右耳电量：高半字节=主耳机，低半字节=副耳机（按 0x20 换边）
 *   7       低半字节=充电盒电量，高半字节=充电标志（bit0=右、bit1=左、bit2=盒）
 *   8       开盖计数
 *   9       颜色码
 *   11..26  加密部分（无需解析）
 */
/**
 * 从原始广播字节里取出**所有** Apple(0x004C) 厂商数据段。
 *
 * 关键：Android 的 ScanRecord.manufacturerSpecificData 是 SparseArray，同一个 company ID
 * 只会保留最后一条。AirPods 常在同一个广播里同时带 0x07(明文电量) 和 0x12(Find My)，
 * 解析后 0x07 会被后面的 0x12 覆盖掉 —— 这就是第三方 app 读不到电量的真正原因。
 * 所以这里自己走一遍 AD 结构，把每个 Apple 段都取出来。
 */
private fun applePayloadsFromRaw(record: ScanRecord?): List<ByteArray> {
    val raw = try {
        ScanRecord::class.java.getMethod("getBytes").invoke(record) as? ByteArray
    } catch (e: Exception) {
        null
    } ?: return emptyList()

    val out = ArrayList<ByteArray>(2)
    var i = 0
    while (i + 1 < raw.size) {
        val len = raw[i].toInt() and 0xFF
        if (len == 0) break                 // 后面的都是 padding
        if (i + len >= raw.size) break      // 越界，丢弃
        val type = raw[i + 1].toInt() and 0xFF
        if (type == 0xFF && len >= 3) {     // 0xFF = Manufacturer Specific Data
            val companyId = ((raw[i + 2].toInt() and 0xFF) shl 8) or (raw[i + 3].toInt() and 0xFF)
            if (companyId == APPLE_MANUFACTURER_ID) {
                out.add(raw.copyOfRange(i + 4, i + len + 1))
            }
        }
        i += len + 1
    }
    return out
}

/** raw 取不到时退回 SparseArray（可能已被同 company ID 的后续段覆盖）。 */
private fun applePayloadsFromRecord(record: ScanRecord?): List<ByteArray> {
    val fromRaw = applePayloadsFromRaw(record)
    if (fromRaw.isNotEmpty()) return fromRaw
    val one = record?.manufacturerSpecificData?.get(APPLE_MANUFACTURER_ID) ?: return emptyList()
    return listOf(one)
}

/** 解析单条 Apple 厂商数据段（payload[0] 必须是 0x07 靠近配对类型）。 */
private fun parseApplePayload(bytes: ByteArray): ParsedPayload? {
    if (bytes.size < 27) return null   // 个别固件会多带字节，只需前 27 字节
    if ((bytes[0].toInt() and 0xFF) != 0x07) return null

    val modelId = ((bytes[3].toInt() and 0xFF) shl 8) or (bytes[4].toInt() and 0xFF)
    val status = bytes[5].toInt() and 0xFF
    val budsByte = bytes[6].toInt() and 0xFF
    val caseByte = bytes[7].toInt() and 0xFF

    val primaryIsLeft = (status and 0x20) != 0
    val primary = budsByte shr 4
    val secondary = budsByte and 0x0F
    val leftNibble = if (primaryIsLeft) primary else secondary
    val rightNibble = if (primaryIsLeft) secondary else primary

    val charging = caseByte shr 4
    val left = nibbleToPercent(leftNibble)
    val right = nibbleToPercent(rightNibble)
    val case = nibbleToPercent(caseByte and 0x0F)
    // 新固件（Pro 2 5B58+、Pro 3 等）会把电量加密，三个 nibble 都是 0x0F。
    // 此时不丢弃报文，标记 batteryUnknown，UI 至少能显示“已检测到设备”。
    val batteryUnknown = left == null && right == null && case == null

    // 佩戴位按主耳机换边
    val primaryInEar = (status and 0x02) != 0
    val secondaryInEar = (status and 0x08) != 0
    val leftInEar = if (primaryIsLeft) primaryInEar else secondaryInEar
    val rightInEar = if (primaryIsLeft) secondaryInEar else primaryInEar

    val model = when (modelId) {
        0x0220 -> "AirPods"
        0x0F20 -> "AirPods 2"
        0x1320 -> "AirPods 3"
        0x1920 -> "AirPods 4"
        0x1B20 -> "AirPods 4 ANC"
        0x0E20 -> "AirPods Pro"
        0x1420, 0x2420 -> "AirPods Pro 2"
        0x2720 -> "AirPods Pro 3"
        0x0A20 -> "AirPods Max"
        else -> "AirPods"
    }

    return ParsedPayload(
        model = model,
        left = left,
        right = right,
        case = case,
        leftInEar = leftInEar,
        rightInEar = rightInEar,
        leftCharging = (charging and 0x02) != 0,
        rightCharging = (charging and 0x01) != 0,
        caseCharging = (charging and 0x04) != 0,
        batteryUnknown = batteryUnknown,
    )
}

/** 从一条扫描记录里找出可解析的 0x07 电量段（一个包里可能有多条 Apple 段）。 */
private fun parseAppleAdvertisement(record: ScanRecord?): ParsedPayload? {
    for (p in applePayloadsFromRecord(record)) {
        parseApplePayload(p)?.let { return it }
    }
    return null
}

class MainActivity : ComponentActivity() {

    private var scanner: BluetoothLeScanner? = null
    private var callback: ScanCallback? = null
    private var permissionRequested = false

    // 状态放在 Activity 层，扫描回调（后台线程）直接写入，Compose 自动重组
    private val batteryState = mutableStateOf(AirPodsState())
    private val scanningState = mutableStateOf(false)
    private val scanErrorState = mutableStateOf<String?>(null)
    private val nowState = mutableStateOf(System.currentTimeMillis())

    // 靠近配对广播：10 秒窗口内选信号最强的一条（参考 PodsCompanion 做法）
    private val recentBeacons = ArrayDeque<BeaconHit>()
    private var pendingBeacon: AirPodsState? = null
    private var pendingCount = 0
    // BLE 扫到的 AirPods 地址集合：用于匹配系统电量广播（即便用户改过耳机名也能认出）
    private val detectedAirPodsAddresses = mutableSetOf<String>()

    // ---- GATT（已停用）----
    // 注意：AirPods 不暴露标准电池服务 0x180F/0x2A19，下面这套 GATT 读取对 AirPods 永远拿不到数据，
    // 且反复 connectGatt 会干扰系统蓝牙链路、抑制 AirPods 的靠近配对广播。已停用调用，
    // AirPods Pro 2/3 的电量改走系统隐藏广播 BATTERY_LEVEL_CHANGED（见 batteryReceiver）。
    private var gatt: BluetoothGatt? = null
    private var gattConnected = false
    private var lastConnectAttempt = 0L
    private var gattReadIndex = 0
    private var gattStartTime = 0L
    private var gattTargetAddress: String? = null
    private val gattValues = mutableStateOf(listOf<Int?>(null, null, null)) // [左, 右, 充电盒]
    private val pendingBatteryReads = ArrayDeque<BluetoothGattCharacteristic>()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != ACTION_BATTERY_LEVEL_CHANGED) return
            val level = intent.getIntExtra(EXTRA_BATTERY_LEVEL, -1)
            android.util.Log.d("AirPodsBatt", "broadcast level=" + level)
            if (level !in 0..100) return
            val device = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            } ?: return
            // AirPods Pro 2/3 的 BLE 广播电量是加密的，真正能拿到百分比的是系统这条隐藏广播
            // （AirPods 经 HFP 上报 +IPHONEACCEV，系统再转成 BATTERY_LEVEL_CHANGED，只给整体电量）。
            // 放宽匹配：设备名含 air/pods，或地址与 BLE 扫到的 AirPods 一致都算，避免改名后漏掉。
            val name = runCatching { device.name }.getOrNull()
            val addr = runCatching { device.address }.getOrNull()
            val matches = (name != null && (name.contains("air", ignoreCase = true) || name.contains("pods", ignoreCase = true))) ||
                (addr != null && addr in detectedAirPodsAddresses)
            if (!matches) return
            val st = batteryState.value
            batteryState.value = st.copy(
                name = name?.takeIf { it.isNotBlank() } ?: st.name.takeIf { it.isNotBlank() } ?: "AirPods",
                external = level,
                lastSeen = System.currentTimeMillis(),
            )
        }
    }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
            val scanGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                grants[Manifest.permission.BLUETOOTH_SCAN] == true
            } else {
                grants[Manifest.permission.ACCESS_FINE_LOCATION] == true
            }
            if (scanGranted) {
                startScan()
            } else {
                scanErrorState.value = "未授予扫描权限，无法检测耳机"
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { App() }
    }

    override fun onResume() {
        super.onResume()
        ContextCompat.registerReceiver(
            this, batteryReceiver,
            IntentFilter(ACTION_BATTERY_LEVEL_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        startScanOrRequestPermission()
        // onResume 立即尝试读一次系统电量（反射），确认通路是否打通
        refreshConnectionStatus()
    }

    override fun onPause() {
        stopScan()
        runCatching { unregisterReceiver(batteryReceiver) }
        super.onPause()
    }

    private fun hasScanPermission(): Boolean {
        val p = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            Manifest.permission.BLUETOOTH_SCAN
        } else {
            Manifest.permission.ACCESS_FINE_LOCATION
        }
        return checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    }

    private fun startScanOrRequestPermission(force: Boolean = false) {
        if (hasScanPermission()) {
            startScan()
            return
        }
        if (force) permissionRequested = true
        val missing = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                missing += Manifest.permission.BLUETOOTH_SCAN
            }
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                missing += Manifest.permission.BLUETOOTH_CONNECT
            }
        } else if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            missing += Manifest.permission.ACCESS_FINE_LOCATION
        }
        permissionLauncher.launch(missing.toTypedArray())
    }

    @SuppressLint("MissingPermission")
    private fun startScan() {
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
        val adapter = manager.adapter
        if (adapter == null) {
            scanErrorState.value = "此设备不支持蓝牙"
            return
        }
        if (!adapter.isEnabled) {
            scanErrorState.value = "请先开启蓝牙"
            return
        }
        val leScanner = adapter.bluetoothLeScanner
        if (leScanner == null) {
            scanErrorState.value = "此设备不支持 BLE 扫描"
            return
        }

        callback?.let { leScanner.stopScan(it) }
        scanner = leScanner
        scanningState.value = true
        scanErrorState.value = null

        callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (batteryState.value.gattSource) return // GATT 数据优先

                val record = result.scanRecord
                // 取出**所有** Apple(0x004C) 段：不再只看 SparseArray 里保留下来的最后一条，
                // 否则 0x07(明文电量) 会被同一个包里的 0x12(Find My) 覆盖掉。
                val appleSegs = applePayloadsFromRecord(record)
                if (appleSegs.isEmpty()) return
                // 只在真正拿到 0x07/27 电量帧时打一条日志，平时保持安静
                if (appleSegs.any { (it[0].toInt() and 0xFF) == 0x07 && it.size >= 27 }) {
                    android.util.Log.d(
                        "AirPodsBattScan",
                        "battery frame addr=" + result.device.address +
                            " rssi=" + result.rssi +
                            " segs=[" + appleSegs.joinToString(",") {
                                "0x%02x/%d".format(it[0].toInt() and 0xFF, it.size)
                            } + "]"
                    )
                }
                runCatching { detectedAirPodsAddresses.add(result.device.address) }
                if (result.rssi < RSSI_THRESHOLD) return

                // 找含明文电量的 0x07 段（≥27 字节）
                if (appleSegs.none { parseApplePayload(it) != null }) {
                    // 只看到 0x12 等无电量段：标记“已检测到”，别让界面一直空着
                    val st = batteryState.value
                    if (st.left == null && st.right == null && st.case == null && st.external == null) {
                        batteryState.value = st.copy(
                            name = st.name.takeIf { it.isNotBlank() } ?: "AirPods",
                            batteryUnknown = true,
                            lastRssi = result.rssi,
                            lastSeen = System.currentTimeMillis(),
                        )
                    }
                    return
                }

                val nowMs = System.currentTimeMillis()
                recentBeacons.addLast(
                    BeaconHit(
                        address = result.device.address,
                        rssi = result.rssi,
                        record = record!!,
                        deviceName = result.device.name?.takeIf { it.contains("air", ignoreCase = true) },
                        time = nowMs,
                    )
                )
                while (recentBeacons.isNotEmpty() && nowMs - recentBeacons.first().time > BEACON_WINDOW_MS) {
                    recentBeacons.removeFirst()
                }
                // 10 秒窗口内取信号最强的一条 —— 通常就是离手机最近的自己的耳机
                val best = recentBeacons.maxByOrNull { it.rssi } ?: return
                if (best.rssi < RSSI_THRESHOLD) return

                val parsed = parseAppleAdvertisement(best.record) ?: return
                val old = batteryState.value
                val oldName = old.name.takeIf { it.contains("air", ignoreCase = true) }
                val candidate = AirPodsState(
                    name = best.deviceName ?: oldName ?: parsed.model,
                    left = parsed.left ?: old.left,
                    right = parsed.right ?: old.right,
                    case = parsed.case ?: old.case,
                    leftInEar = parsed.leftInEar,
                    rightInEar = parsed.rightInEar,
                    leftCharging = parsed.leftCharging,
                    rightCharging = parsed.rightCharging,
                    caseCharging = parsed.caseCharging,
                    batteryUnknown = parsed.batteryUnknown,
                    lastRssi = best.rssi,
                    lastSeen = nowMs,
                )

                // 去抖：连续 STABLE_COUNT 条一致才更新界面
                val prev = pendingBeacon
                pendingBeacon = if (prev != null && similar(prev, candidate)) {
                    pendingCount++
                    prev
                } else {
                    pendingCount = 1
                    candidate
                }
                if (pendingCount >= STABLE_COUNT) {
                    batteryState.value = pendingBeacon!!.copy(lastSeen = nowMs)
                }
            }

            // setReportDelay(5000) 时结果走批量回调 —— MaterialPods 就是靠这个通道拿到
            // 小米 ROM 在普通通道里剥掉的 AirPods 电量帧。
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                android.util.Log.d("AirPodsBattScan", "onBatchScanResults n=" + results.size)
                for (r in results) onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, r)
            }

            override fun onScanFailed(errorCode: Int) {
                scanningState.value = false
                scanErrorState.value = "扫描失败（错误码 $errorCode）"
            }
        }

        try {
            // 对齐 MaterialPods 的配置：BALANCED + setLegacy(false) + setPhy(ALL)。
            // 电量帧体积超 legacy 上限，必须靠扩展广播才能收到。
            // 完全对齐 MaterialPods 的扫描配置（从 dumpsys 读到的真实注册参数）：
            //   BALANCED + LEGACY=true + PHY=1M + DELAY_MS=5000 + Filter(Apple MSD, 27字节掩码)
            // 关键差异是 setReportDelay(5000)：结果走批量通道，
            // 普通通道里被 ROM 剥掉的 0x07/27 电量帧能从批量通道拿到。
            val settings = ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_BALANCED)
                .setReportDelay(5000)
                .build()
            val filters = listOf(
                ScanFilter.Builder()
                    .setManufacturerData(APPLE_MANUFACTURER_ID, ByteArray(27), ByteArray(27))
                    .build()
            )
            leScanner.startScan(filters, settings, callback)
            android.util.Log.d("AirPodsBattScan", "CFG=BALANCED+DELAY5000+AppleFilter27")
            android.util.Log.d("AirPodsBattScan", "startScan OK")
        } catch (e: SecurityException) {
            scanningState.value = false
            scanErrorState.value = "缺少蓝牙权限"
        }
    }

    /** 两条读数是否“一致”：电量相差不超过 2%，状态标志完全相同 */
    private fun similar(a: AirPodsState, b: AirPodsState): Boolean {
        fun close(x: Int?, y: Int?) =
            x == null || y == null || abs(x - y) <= CHANGE_TOLERANCE
        return close(a.left, b.left) &&
            close(a.right, b.right) &&
            close(a.case, b.case) &&
            a.leftInEar == b.leftInEar &&
            a.rightInEar == b.rightInEar &&
            a.leftCharging == b.leftCharging &&
            a.rightCharging == b.rightCharging &&
            a.caseCharging == b.caseCharging
    }


    // ---- GATT 电池服务读取 ----

    private val gattCallback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            android.util.Log.d("AirPodsGatt", "state status=" + status + " newState=" + newState)
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                gattConnected = true
                android.util.Log.d("AirPodsGatt", "connected -> discoverServices")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                gattConnected = false
                g.close()
                if (gatt === g) gatt = null
                batteryState.value = batteryState.value.copy(gattSource = false)
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) return
            gattValues.value = listOf(null, null, null)
            gattReadIndex = 0
            pendingBatteryReads.clear()
            val batteryChars = g.services
                .filter { it.uuid == BATTERY_SERVICE_UUID }
                .mapNotNull { it.getCharacteristic(BATTERY_LEVEL_UUID) }
            if (batteryChars.isNotEmpty()) {
                android.util.Log.d("AirPodsGatt", "FOUND " + batteryChars.size + " battery services (LE)")
            }
            pendingBatteryReads.addAll(batteryChars)
            readNextBattery(g)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            ch: BluetoothGattCharacteristic,
            readStatus: Int
        ) {
            val bytes = ch.value
            if (readStatus == BluetoothGatt.GATT_SUCCESS && ch.uuid == BATTERY_LEVEL_UUID) {
                val value = bytes?.getOrNull(0)?.toInt()?.and(0xFF)
                if (value != null && value in 0..100) {
                    val list = gattValues.value.toMutableList()
                    if (gattReadIndex < list.size) {
                        list[gattReadIndex] = value
                        gattValues.value = list
                        android.util.Log.d(
                            "AirPodsGatt",
                            "read #" + gattReadIndex + " = " + value + " all=" + list
                        )
                    }
                    gattReadIndex++
                    applyGattValues(list)
                }
            }
            readNextBattery(g)
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectToAirPods() {
        val now = System.currentTimeMillis()
        if (now - lastConnectAttempt < 8_000) return
        lastConnectAttempt = now
        try {
            val manager = getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager
            val adapter = manager.adapter ?: return
            // 部分 ROM 的 getConnectedDevices(HEADSET) 会抛异常，直接用已配对列表
            val device = adapter.bondedDevices
                .firstOrNull { it.name?.contains("air", ignoreCase = true) == true }
                ?: return
            gatt?.close()
            gattTargetAddress = device.address
            gattStartTime = now
            android.util.Log.d("AirPodsGatt", "connecting to " + device.name + " " + device.address)
            gatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: Exception) {
            android.util.Log.e("AirPodsGatt", "connect failed", e)
        }
    }

    @SuppressLint("MissingPermission")
    private fun readNextBattery(g: BluetoothGatt) {
        val ch = pendingBatteryReads.removeFirstOrNull() ?: return
        g.readCharacteristic(ch)
    }

    private fun applyGattValues(list: List<Int?>) {
        if (list.none { it != null }) return
        val st = batteryState.value
        batteryState.value = st.copy(
            left = list[0] ?: st.left,
            right = list[1] ?: st.right,
            case = list[2] ?: st.case,
            gattSource = true,
            lastSeen = System.currentTimeMillis(),
        )
    }

    @SuppressLint("MissingPermission")
    private fun refreshGattBattery() {
        val g = gatt
        val now = System.currentTimeMillis()
        if (g == null || !gattConnected) {
            if (batteryState.value.gattSource) {
                batteryState.value = batteryState.value.copy(gattSource = false)
            }
            // 连接对象还在等待中（60s 内）就不要反复 close 重建，给它时间完成
            if (g == null || now - gattStartTime > 60_000) {
                connectToAirPods()
            }
            return
        }
        gattReadIndex = 0
        pendingBatteryReads.clear()
        g.services
            .filter { it.uuid == BATTERY_SERVICE_UUID }
            .mapNotNull { it.getCharacteristic(BATTERY_LEVEL_UUID) }
            .let { pendingBatteryReads.addAll(it) }
        readNextBattery(g)
    }

    /**
     * 确认 AirPods 是否还经系统蓝牙连着；连着就用反射读系统缓存的电量并续 lastSeen。
     * AirPods Pro 2 的 BLE 广播电量报文是 type 0x12 短包（连接态）或被 ROM 限制，
     * 第三方解析困难。最可靠的是直接读系统已解析好的电量：反射调 BluetoothDevice.getBatteryLevel()。
     * 注意：部分 ROM（如 HyperOS）对第三方 getConnectedDevices 返回空，故改用 bondedDevices 匹配。
     */
    @SuppressLint("MissingPermission")
    private fun refreshConnectionStatus() {
        val now = System.currentTimeMillis()
        val manager = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager ?: return
        // 先尝试 connected 列表；若为空（HyperOS 等会限制），回退到 bondedDevices 里名字含 air/pods 的
        val connected = runCatching {
            manager.getConnectedDevices(BluetoothProfile.HEADSET) +
                manager.getConnectedDevices(BluetoothProfile.A2DP)
        }.getOrDefault(emptyList())
        val ourDevice = connected.firstOrNull { d ->
            runCatching {
                val n = d.name
                (n != null && (n.contains("air", ignoreCase = true) || n.contains("pods", ignoreCase = true))) ||
                    d.address in detectedAirPodsAddresses
            }.getOrDefault(false)
        } ?: run {
            // connected 为空时回退：从已配对设备里找 AirPods
            runCatching {
                manager.adapter?.bondedDevices?.firstOrNull { d ->
                    val n = runCatching { d.name }.getOrNull()
                    (n != null && (n.contains("air", ignoreCase = true) || n.contains("pods", ignoreCase = true))) ||
                        d.address in detectedAirPodsAddresses
                }
            }.getOrNull()
        }
        if (ourDevice != null) {
            runCatching { detectedAirPodsAddresses.add(ourDevice.address) }
            // 反射读系统电量（API 28+ 隐藏方法 getBatteryLevel()）
            val level = readDeviceBatteryLevel(ourDevice)
            val st = batteryState.value
            if (level != null && level in 0..100) {
                android.util.Log.d("AirPodsBatt", "device.getBatteryLevel() = $level")
                batteryState.value = st.copy(
                    name = runCatching { ourDevice.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: st.name.takeIf { it.isNotBlank() } ?: "AirPods",
                    external = level,
                    lastSeen = now,
                )
            } else if (st.external != null) {
                batteryState.value = st.copy(lastSeen = now)
            }
        }
    }

    /** 反射调用 BluetoothDevice.getBatteryLevel()（系统隐藏 API，第三方无法直接调，反射可读）。 */
    private fun readDeviceBatteryLevel(device: BluetoothDevice): Int? = try {
        val m = BluetoothDevice::class.java.getMethod("getBatteryLevel")
        m.invoke(device) as? Int
    } catch (e: Exception) {
        android.util.Log.d("AirPodsBatt", "getBatteryLevel reflect failed: ${e.message}")
        null
    }

    private fun stopScan() {
        scanningState.value = false
        callback?.let { scanner?.stopScan(it) }
        scanner = null
    }

    // ---------------- UI（对齐 main.png 设计稿，适配手机竖屏） ----------------

    @Composable
    private fun App() {
        LaunchedEffect(Unit) {
            while (true) {
                nowState.value = System.currentTimeMillis()
                delay(1_000)
            }
        }
        LaunchedEffect(Unit) {
            while (true) {
                delay(5_000)
                refreshConnectionStatus()
            }
        }

        val battery = batteryState.value
        val scanning = scanningState.value
        val error = scanErrorState.value
        val now = nowState.value
        val connected = battery.isFresh(now)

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

                // 主卡片：大百分比 + 设备名 + 状态
                HeroCard(battery = battery, scanning = scanning, now = now)

                // 三个部件行
                ComponentRow(
                    label = "左耳",
                    percent = battery.left,
                    accent = Blue,
                    status = budStatus(battery.left, battery.leftInEar, battery.leftCharging, battery.gattSource)
                )
                ComponentRow(
                    label = "右耳",
                    percent = battery.right,
                    accent = Purple,
                    status = budStatus(battery.right, battery.rightInEar, battery.rightCharging, battery.gattSource)
                )
                ComponentRow(
                    label = "充电盒",
                    percent = battery.case,
                    accent = Green,
                    status = caseStatus(battery.case, battery.caseCharging, battery.gattSource)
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
                        if (connected) "已连接，持续监听电量变化…"
                        else if (battery.batteryUnknown) "已检测到 ${battery.name}。HyperOS 限制了第三方读取 AirPods 电量广播，请以系统状态栏/小组件为准"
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
    private fun HeroCard(battery: AirPodsState, scanning: Boolean, now: Long) {
        Card(
            modifier = Modifier.fillMaxWidth(),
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
                        heroStatus(battery, scanning, now),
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

    private fun heroStatus(b: AirPodsState, scanning: Boolean, now: Long): String = when {
        b.caseCharging && b.hasData -> "充电盒充电中"
        b.leftInEar || b.rightInEar -> "使用中"
        b.isFresh(now) -> if (b.batteryUnknown) "已连接（整体电量）" else "已连接"
        b.batteryUnknown && b.name.isNotBlank() -> "已检测到 ${b.name}，电量受系统限制不可读"
        b.hasData -> "未连接"
        scanning -> "正在扫描 AirPods…"
        else -> "未检测到 AirPods"
    }

    private fun budStatus(
        percent: Int?,
        inEar: Boolean,
        charging: Boolean,
        gattSource: Boolean,
    ): String = when {
        percent == null -> "等待数据"
        gattSource -> "已连接"
        charging -> "充电中"
        inEar -> "使用中"
        else -> "在充电盒中"
    }

    private fun caseStatus(percent: Int?, charging: Boolean, gattSource: Boolean): String = when {
        percent == null -> "等待数据"
        gattSource -> "已连接"
        charging -> "充电中"
        else -> "未在充电"
    }
}
