package com.einsli.airpodsbattery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.Context

/** 只查询实际的音频连接。BluetoothManager.getConnectedDevices 仅适用于 GATT。 */
@SuppressLint("MissingPermission")
internal class AudioDevices(
    private val adapter: BluetoothAdapter,
    private val onChange: () -> Unit,
) : BluetoothProfile.ServiceListener {
    private val proxies = mutableMapOf<Int, BluetoothProfile>()
    private var closed = false

    fun start(context: Context) {
        for (profile in listOf(BluetoothProfile.A2DP, BluetoothProfile.HEADSET)) {
            runCatching { adapter.getProfileProxy(context, this, profile) }
        }
    }

    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
        if (closed) {
            adapter.closeProfileProxy(profile, proxy)
            return
        }
        proxies[profile] = proxy
        onChange()
    }

    override fun onServiceDisconnected(profile: Int) {
        proxies.remove(profile)
        if (!closed) onChange()
    }

    fun airPods(): List<BluetoothDevice> = proxies.values.flatMap { proxy ->
        runCatching { proxy.connectedDevices }.getOrDefault(emptyList())
    }.distinctBy { it.address }.filter { device ->
        runCatching {
            device.bondState == BluetoothDevice.BOND_BONDED &&
                device.name?.contains("AirPods", ignoreCase = true) == true
        }.getOrDefault(false)
    }

    fun close() {
        closed = true
        proxies.toMap().forEach { (profile, proxy) ->
            runCatching { adapter.closeProfileProxy(profile, proxy) }
        }
        proxies.clear()
    }
}
