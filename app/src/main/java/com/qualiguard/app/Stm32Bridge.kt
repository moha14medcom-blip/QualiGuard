package com.qualiguard.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class Stm32Bridge(private val context: Context, private val onStart: (Double?) -> Unit) : SerialInputOutputManager.Listener {
    companion object { const val ACTION_USB_PERMISSION = "com.qualiguard.app.USB_PERMISSION" }
    private var port: UsbSerialPort? = null
    private var manager: SerialInputOutputManager? = null
    private val buffer = StringBuilder()
    private val io = Executors.newSingleThreadExecutor()
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action != ACTION_USB_PERMISSION || !i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) return
            @Suppress("DEPRECATION")
            val dev = i.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            connect(dev)
        }
    }
    fun start() {
        try { context.registerReceiver(receiver, IntentFilter(ACTION_USB_PERMISSION)) } catch (_: Exception) { }
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()?.device ?: return
        if (usb.hasPermission(device)) connect(device) else {
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_USB_PERMISSION), PendingIntent.FLAG_IMMUTABLE)
            usb.requestPermission(device, pi)
        }
    }
    private fun connect(device: UsbDevice) {
        try {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val driver = UsbSerialProber.getDefaultProber().probeDevice(device) ?: return
            val connection = usb.openDevice(device) ?: return
            val serial = driver.ports.firstOrNull() ?: return
            serial.open(connection)
            serial.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            port = serial
            manager = SerialInputOutputManager(serial, this).also { io.execute(it) }
        } catch (_: Exception) { }
    }
    override fun onNewData(data: ByteArray) {
        synchronized(buffer) {
            buffer.append(String(data, StandardCharsets.UTF_8))
            while (buffer.contains("\n") || buffer.contains("\r")) {
                val n = (buffer.indexOf("\n").takeIf { it >= 0 } ?: Int.MAX_VALUE).coerceAtMost(buffer.indexOf("\r").takeIf { it >= 0 } ?: Int.MAX_VALUE)
                if (n == Int.MAX_VALUE) break
                val line = buffer.substring(0, n).trim(); buffer.delete(0, n + 1)
                if (line.startsWith("START", true)) onStart(Regex("START:(.+)", RegexOption.IGNORE_CASE).find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull())
            }
        }
    }
    override fun onRunError(e: Exception) {}
    fun sendVerdict(pass: Boolean) { try { port?.write((if (pass) "SERVO_PASS\n" else "SERVO_REJECT\n").toByteArray(StandardCharsets.US_ASCII), 1000) } catch (_: Exception) { } }
    fun close() { try { manager?.stop(); port?.close(); context.unregisterReceiver(receiver) } catch (_: Exception) { } }
}
