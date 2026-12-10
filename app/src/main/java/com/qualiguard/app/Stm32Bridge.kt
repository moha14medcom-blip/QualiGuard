package com.qualiguard.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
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
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    if (!intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) return
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                    connect(device)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
                    requestPermission(device)
                }
            }
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else @Suppress("DEPRECATION") context.registerReceiver(receiver, filter)
            receiverRegistered = true
        } catch (_: Exception) { }
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        UsbSerialProber.getDefaultProber().findAllDrivers(usb).firstOrNull()?.device?.let(::requestPermission)
    }

    private fun requestPermission(device: UsbDevice) {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (usb.hasPermission(device)) connect(device) else {
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            usb.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent, flags))
        }
    }

    @Synchronized private fun connect(device: UsbDevice) {
        try {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val driver = UsbSerialProber.getDefaultProber().probeDevice(device) ?: return
            val connection = usb.openDevice(device) ?: return
            val serial = driver.ports.firstOrNull() ?: return
            manager?.stop()
            port?.close()
            serial.open(connection)
            serial.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serial.dtr = true
            serial.rts = true
            port = serial
            manager = SerialInputOutputManager(serial, this).also { io.execute(it) }
        } catch (_: Exception) { }
    }

    override fun onNewData(data: ByteArray) {
        synchronized(buffer) {
            buffer.append(String(data, StandardCharsets.UTF_8))
            while (true) {
                val newline = buffer.indexOf("\n")
                if (newline < 0) break
                val line = buffer.substring(0, newline).trim().removeSuffix("\r")
                buffer.delete(0, newline + 1)
                if (line.startsWith("START", ignoreCase = true)) {
                    val weight = Regex("START:(.+)", RegexOption.IGNORE_CASE).find(line)?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                    onStart(weight)
                }
            }
        }
    }

    override fun onRunError(e: Exception) { }
    fun sendVerdict(pass: Boolean) {
        try { port?.write((if (pass) "SERVO_PASS\n" else "SERVO_REJECT\n").toByteArray(StandardCharsets.US_ASCII), 1000) } catch (_: Exception) { }
    }
    fun close() {
        try { manager?.stop(); port?.close() } catch (_: Exception) { }
        if (receiverRegistered) try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        receiverRegistered = false
        io.shutdownNow()
    }
}
