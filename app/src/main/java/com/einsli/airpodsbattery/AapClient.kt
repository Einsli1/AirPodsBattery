package com.einsli.airpodsbattery

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException
import kotlin.concurrent.thread

// 仅与系统已配对且已连接音频的耳机通信。不发设置指令，不修改耳机配置。
internal class AapClient(
    private val device: BluetoothDevice,
    private val onBattery: (AirPodsState) -> Unit,
    private val onFailure: (String, Boolean) -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var stopped = false
    @Volatile private var socket: BluetoothSocket? = null
    private val timeout = Runnable { fail("AAP 等待超时", true) }

    @SuppressLint("MissingPermission")
    fun start() {
        main.postDelayed(timeout, 10_000)
        thread(name = "AirPods-AAP") {
            var stage = "系统未开放 AAP 通道"
            try {
                // createL2capChannel 是 LE，无法连接经典蓝牙 PSM 0x1001。
                // 仅在系统公开此方法时使用，调用被拒绝则退回 BLE。
                val factory = BluetoothDevice::class.java.getMethod("createL2capSocket", Int::class.javaPrimitiveType)
                val channel = factory.invoke(device, 0x1001) as BluetoothSocket
                socket = channel
                channel.use {
                    if (stopped) return@thread
                    stage = "AAP 连接失败"
                    channel.connect()
                    stage = "AAP 通道已断开"
                    val out = channel.outputStream
                    // AAP handshake + notification subscription.
                    out.write(byteArrayOf(0, 0, 4, 0, 1, 0, 2, 0, 0, 0, 0, 0, 0, 0, 0, 0))
                    out.write(byteArrayOf(4, 0, 4, 0, 15, 0, -1, -1, -2, -1))
                    out.flush()
                    val input = channel.inputStream
                    val buffer = ByteArray(65535)
                    while (!stopped) {
                        val n = input.read(buffer)
                        if (n <= 0) throw IOException()
                        val state = parseAapBattery(buffer.copyOf(n)) ?: continue
                        main.post {
                            if (stopped) return@post
                            if (state.hasData) {
                                main.removeCallbacks(timeout)
                                main.postDelayed(timeout, 180_000)
                            }
                            onBattery(state)
                        }
                    }
                }
            } catch (e: Exception) {
                val reason = stage
                main.post {
                    if (!stopped) {
                        Log.i("AirPodsAAP", "$reason (${e.cause?.javaClass?.simpleName ?: e.javaClass.simpleName})")
                        fail(reason, e !is NoSuchMethodException && e !is IllegalAccessException && e !is SecurityException)
                    }
                }
            }
        }
    }

    private fun fail(reason: String, retryable: Boolean) {
        if (stopped) return
        stop()
        onFailure(reason, retryable)
    }

    fun stop() {
        stopped = true
        main.removeCallbacks(timeout)
        runCatching { socket?.close() }
    }
}
