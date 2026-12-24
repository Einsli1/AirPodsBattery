package com.einsli.airpodsbattery

import org.junit.Assert.*
import org.junit.Test

class BatteryDataTest {
    private fun ble(status: Int, buds: Int, flags: Int) = byteArrayOf(
        7, 25, 1, 0x14, 0x20, status.toByte(), buds.toByte(), flags.toByte(), 42
    ).copyOf(27)

    private val report = byteArrayOf(
        4, 0, 4, 0, 4, 0, 3, 2, 1, 100, 2, 1, 4, 1, 99, 1, 1, 8, 1, 17, 2, 1
    )

    @Test fun exactAapUsesIdsNotPosition() {
        val s = parseAapBattery(report)!!
        assertEquals(99, s.left)
        assertEquals(100, s.right)
        assertEquals(17, s.case)
        assertTrue(s.leftCharging)
        assertFalse(s.rightCharging)
        assertEquals(BatterySource.AAP, s.source)
    }

    @Test fun disconnectedCaseAndInvalidLevelsAreNotZero() {
        val frame = report.clone()
        frame[9] = -1
        frame[14] = 0
        frame[20] = 4
        val s = parseAapBattery(frame)!!
        assertNull(s.case)
        assertNull(s.right)
        assertEquals(0, s.left)
    }

    @Test fun malformedAndNonBatteryMessagesAreIgnored() {
        for (size in report.indices) assertNull(parseAapBattery(report.copyOf(size)))
        assertNull(parseAapBattery(report.clone().apply { this[4] = 15 }))
        assertNull(parseAapBattery(report.clone().apply { this[6] = -1 }))
        assertNull(parseApplePayload(ble(0, 1, 2).apply { this[1] = 20 }))
        assertNull(parseApplePayload(ble(0, 1, 2).apply { this[3] = 3 }))
    }

    @Test fun littleEndianAndDuplicateCompanyBlocks() {
        val raw = byteArrayOf(2, 1, 6, 4, -1, 76, 0, 18, 30, -1, 76, 0) +
            ble(0x20, 0x86, 0x49) + byteArrayOf(4, -1, 76, 0, 18)
        val reading = parseAdvertisement(raw)!!
        assertEquals(42, reading.lidCounter)
        assertEquals(65, reading.state.left)
        assertEquals(85, reading.state.right)
        assertEquals(95, reading.state.case)
        assertTrue(reading.state.caseCharging)
        for (i in 0 until 39) assertNull(parseAdvertisement(raw.copyOf(i)))
        assertNull(parseAdvertisement(raw.clone().apply { this[10] = 0; this[11] = 76 }))
    }

    @Test fun leftAndRightFlagsFollowOrder() {
        val a = parseApplePayload(ble(0x22, 0x86, 0x19))!!
        val b = parseApplePayload(ble(0x09, 0x68, 0x29))!!
        assertEquals(a, b)
        assertTrue(a.state.leftInEar)
        assertTrue(a.state.leftCharging)
        assertFalse(a.state.rightCharging)
    }

    @Test fun latestWinsEvenIfOlderFrameIsStronger() {
        val tracker = BatteryReadings()
        val old = parseApplePayload(ble(0, 0x87, 9))!!
        val new = parseApplePayload(ble(0, 0x74, 15))!!
        tracker.observe("A", old, -35, 10)
        tracker.observe("A", new, -65, 30)
        tracker.observe("A", old, -25, 20)
        assertEquals(75, tracker.current(31).left)
        assertNull(tracker.current(31).case)
        tracker.observe("B", parseApplePayload(ble(0, 0xf9, 7))!!, -30, 32)
        assertNull(tracker.current(33).left)
        assertEquals(95, tracker.current(33).right)
        assertTrue(tracker.current(16_000).hasData)
        assertFalse(tracker.current(23_000).hasData)
    }

    @Test fun delayedBatchCannotKeepStrongerOldDeviceOnScreen() {
        val tracker = BatteryReadings()
        val pro = parseApplePayload(ble(0x20, 0x68, 7))!!
        tracker.observe("A", pro, -35, 1)
        tracker.observe("B", pro, -65, 15_000)
        assertEquals("B", tracker.nearest(15_001)?.address)
        assertNull(tracker.nearest(38_000))
    }

    @Test fun connectedProRejectsNearbyMaxAndExpiredValues() {
        val tracker = BatteryReadings()
        tracker.connectedName = "我的 AirPods Pro"
        val pro = parseApplePayload(ble(0x20, 0x68, 7))!!
        val max = parseApplePayload(ble(0, 0xaa, 15).apply { this[3] = 10 })!!
        tracker.observe("Pro", pro, -65, 100)
        tracker.observe("Max", max, -30, 110)
        assertEquals(85, tracker.current(150).left)
        tracker.aap = parseAapBattery(report)
        tracker.system = AirPodsState(external = 90, source = BatterySource.SYSTEM)
        assertEquals(BatterySource.NONE, tracker.current(180_001).source)
    }

    @Test fun onePercentStepsSurviveUpdates() {
        val tracker = BatteryReadings()
        for (level in 100 downTo 0) {
            tracker.aap = parseAapBattery(report.clone().apply { this[14] = level.toByte() })
            assertEquals(level, tracker.current(100).left)
        }
    }

    @Test fun preciseDisconnectFallsBackWithoutMixingSources() {
        val tracker = BatteryReadings()
        tracker.system = AirPodsState(source = BatterySource.SYSTEM, external = 90)
        tracker.observe("A", parseApplePayload(ble(0, 0x86, 8))!!, -50, 5)
        tracker.aap = parseAapBattery(report)
        assertEquals(99, tracker.current(10).left)
        tracker.aap = null
        assertEquals(85, tracker.current(10).left)
        tracker.observe("A", parseApplePayload(ble(0, 0xff, 15))!!, -50, 11)
        assertEquals(90, tracker.current(12).overall)
        assertNull(tracker.current(12).case)
        assertFalse(tracker.current(61_000).hasData)
        tracker.clear()
        assertFalse(tracker.current(61_001).hasData)
    }
}
