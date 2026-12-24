package com.einsli.airpodsbattery

internal enum class BatterySource { NONE, AAP, BLE, SYSTEM, DEMO }

internal data class AirPodsState(
    val name: String = "",
    val model: String = "",
    val left: Int? = null,
    val right: Int? = null,
    val case: Int? = null,
    val leftInEar: Boolean = false,
    val rightInEar: Boolean = false,
    val leftCharging: Boolean = false,
    val rightCharging: Boolean = false,
    val caseCharging: Boolean = false,
    val lastSeen: Long = 0L, // elapsedRealtime 毫秒
    val external: Int? = null,
    val lastRssi: Int? = null,
    val source: BatterySource = BatterySource.NONE,
) {
    val overall: Int? get() = left ?: right ?: case ?: external
    val hasData: Boolean get() = overall != null
    val batteryUnknown: Boolean get() = source == BatterySource.BLE && !hasData
    val sourceText: String get() = when (source) {
        BatterySource.AAP -> "AAP · 设备上报"
        BatterySource.BLE -> if (hasData) "BLE · 每 10% 一档" else "BLE · 暂无电量"
        BatterySource.SYSTEM -> "系统 · 整体电量"
        BatterySource.DEMO -> "演示数据"
        BatterySource.NONE -> ""
    }
}

internal const val APPLE_MANUFACTURER_ID = 0x004C
// HyperOS 实机的批量上报间隔偶尔超过 15 秒，留出一轮回调的余量。
internal const val BLE_FRESH_MS = 22_000L
private fun ByteArray.u(i: Int) = this[i].toInt() and 0xff

internal data class BleReading(val state: AirPodsState, val lidCounter: Int)

// AD 长度包含类型字节，不包含长度本身。公司 ID 为小端，保留重复的厂商段。
internal fun parseAdvertisement(raw: ByteArray): BleReading? {
    var i = 0
    while (i < raw.size) {
        val length = raw.u(i)
        val end = i + 1 + length
        if (length == 0 || end > raw.size) break
        if (length >= 30 && raw.u(i + 1) == 0xff &&
            (raw.u(i + 2) or (raw.u(i + 3) shl 8)) == APPLE_MANUFACTURER_ID
        ) {
            parseApplePayload(raw.copyOfRange(i + 4, end))?.let { return it }
        }
        i = end
    }
    return null
}

private fun estimate(n: Int): Int? = when (n) {
    in 0..9 -> n * 10 + 5
    10 -> 100
    else -> null
}

internal fun parseApplePayload(bytes: ByteArray): BleReading? {
    if (bytes.size < 27 || bytes.u(0) != 7 || bytes.u(1) != 25) return null
    val model = when ((bytes.u(3) shl 8) or bytes.u(4)) {
        0x0220 -> "AirPods"
        0x0F20 -> "AirPods 2"
        0x1320 -> "AirPods 3"
        0x1920 -> "AirPods 4"
        0x1B20 -> "AirPods 4 ANC"
        0x0E20 -> "AirPods Pro"
        0x1420, 0x2420 -> "AirPods Pro 2"
        0x2720 -> "AirPods Pro 3"
        0x0A20, 0x1F20 -> "AirPods Max"
        else -> return null
    }
    val status = bytes.u(5)
    val buds = bytes.u(6)
    val flags = bytes.u(7)
    // 0x20 置位时，低半字节及 0x10 充电标志属于左耳。
    val lowIsLeft = status and 0x20 != 0
    val low = estimate(buds and 15)
    val high = estimate(buds shr 4)
    val state = AirPodsState(
        name = model, model = model, source = BatterySource.BLE,
        left = if (lowIsLeft) low else high,
        right = if (lowIsLeft) high else low,
        case = estimate(flags and 15),
        leftCharging = flags and (if (lowIsLeft) 0x10 else 0x20) != 0,
        rightCharging = flags and (if (lowIsLeft) 0x20 else 0x10) != 0,
        caseCharging = flags and 0x40 != 0,
        leftInEar = status and (if (lowIsLeft) 2 else 8) != 0,
        rightInEar = status and (if (lowIsLeft) 8 else 2) != 0,
    )
    return BleReading(state, bytes.u(8))
}

// 一条 L2CAP 消息是一帧 AAP。按部件编号解析，不能假定记录顺序固定。
// https://github.com/librepods-org/librepods/blob/main/docs/AAP%20Definitions.md
internal fun parseAapBattery(bytes: ByteArray): AirPodsState? {
    if (bytes.size < 7 || bytes.u(0) != 4 || bytes.u(1) != 0 ||
        bytes.u(2) != 4 || bytes.u(3) != 0 || bytes.u(4) != 4 || bytes.u(5) != 0
    ) return null
    val count = bytes.u(6)
    if (count !in 1..3 || bytes.size != 7 + 5 * count) return null
    var state = AirPodsState(source = BatterySource.AAP)
    for (i in 7 until bytes.size step 5) {
        val level = bytes.u(i + 2)
        val status = bytes.u(i + 3)
        if (bytes.u(i + 1) != 1 || bytes.u(i + 4) != 1 || level > 100 || status !in 1..2) continue
        val charging = status == 1
        state = when (bytes.u(i)) {
            4 -> state.copy(left = level, leftCharging = charging)
            2 -> state.copy(right = level, rightCharging = charging)
            8 -> state.copy(case = level, caseCharging = charging)
            1 -> state.copy(external = level, leftCharging = charging)
            else -> state
        }
    }
    return state
}

internal data class Beacon(val address: String, val state: AirPodsState, val lidCounter: Int)

// 各地址只保留最新一帧。按强度选设备，不按强度选同一设备的历史电量。
internal class BatteryReadings {
    private val beacons = mutableMapOf<String, Beacon>()
    var connectedName: String? = null
    var aap: AirPodsState? = null
    var system: AirPodsState? = null

    fun observe(address: String, reading: BleReading, rssi: Int, time: Long) {
        if (rssi !in -90..0 || time <= (beacons[address]?.state?.lastSeen ?: -1)) return
        val state = reading.state.copy(lastSeen = time, lastRssi = rssi)
        beacons[address] = Beacon(address, state, reading.lidCounter)
    }

    fun nearest(now: Long): Beacon? {
        beacons.values.removeAll { now - it.state.lastSeen > BLE_FRESH_MS }
        val family = when {
            connectedName?.contains("AirPods Pro", true) == true -> "AirPods Pro"
            connectedName?.contains("AirPods Max", true) == true -> "AirPods Max"
            else -> null
        }
        return beacons.values.asSequence()
            .filter { family == null || it.state.model.startsWith(family) }
            .maxWithOrNull(compareBy<Beacon> { now - it.state.lastSeen <= 10_000 }
                .thenBy { it.state.lastRssi }.thenBy { it.state.lastSeen })
    }

    fun current(now: Long): AirPodsState {
        val ble = nearest(now)?.state
        val precise = aap?.takeIf { it.hasData && now - it.lastSeen < 180_000 }
        val overall = system?.takeIf { it.hasData && now - it.lastSeen < 60_000 }
        // BLE 地址可能轮换，不能把附近设备的读数拼到已连接的耳机上。
        return precise ?: ble?.takeIf { it.hasData } ?: overall ?: ble ?: AirPodsState(name = connectedName.orEmpty())
    }

    fun clear() {
        beacons.clear()
        connectedName = null
        aap = null
        system = null
    }
}
