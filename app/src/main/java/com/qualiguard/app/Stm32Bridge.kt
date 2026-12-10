package com.qualiguard.app

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import com.hoho.android.usbserial.driver.Ch34xSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors

class Stm32Bridge(
    private val context: Context,
    private val onStart: (Double?) -> Unit,
    private val onStatus: (String) -> Unit = {},
    private val onLine: (String) -> Unit = {}
) : SerialInputOutputManager.Listener {
    companion object {
        const val ACTION_USB_PERMISSION = "com.qualiguard.app.USB_PERMISSION"
        private const val STATUS_WAITING = "STM32: Waiting USB..."
        private const val STATUS_DENIED = "STM32: Permission Denied"
        private const val STATUS_CONNECTED = "STM32: Connected"
    }

    private var port: UsbSerialPort? = null
    private var manager: SerialInputOutputManager? = null
    private val buffer = StringBuilder()
    private val io = Executors.newSingleThreadExecutor()
    private var receiverRegistered = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        connect(device)
                    } else {
                        showStatus(STATUS_DENIED)
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scanAndConnect()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    @Suppress("DEPRECATION")
                    val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
                    if (device == null || device == port?.driver?.device) disconnect()
                    scanAndConnect()
                }
            }
        }
    }

    fun start() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
        } catch (_: Exception) {
            // Scanning still works even if a duplicate receiver registration is attempted.
        }
        scanAndConnect()
    }

    /** Rescan the USB host after returning to the foreground or receiving an attach event. */
    fun scan() = scanAndConnect()

    private fun scanAndConnect() {
        showStatus(STATUS_WAITING)
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usb).toMutableList()
        if (drivers.isEmpty()) {
            // The default VID/PID table can miss CH340 variants; try the CH34x driver directly.
            usb.deviceList.values.forEach { device ->
                try {
                    drivers.add(Ch34xSerialDriver(device))
                } catch (_: Exception) {
                    // Not a device supported by this CH34x driver.
                }
            }
        }
        val driver = drivers.firstOrNull() ?: return
        requestPermission(driver.device)
    }

    private fun driverFor(device: UsbDevice): UsbSerialDriver? {
        val prober = UsbSerialProber.getDefaultProber()
        return prober.probeDevice(device) ?: try {
            Ch34xSerialDriver(device)
        } catch (_: Exception) {
            null
        }
    }

    private fun requestPermission(device: UsbDevice) {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        if (usb.hasPermission(device)) {
            connect(device)
        } else {
            showStatus(STATUS_WAITING)
            val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            usb.requestPermission(device, PendingIntent.getBroadcast(context, device.deviceId, intent, flags))
        }
    }

    @Synchronized private fun connect(device: UsbDevice) {
        try {
            val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
            val driver = driverFor(device) ?: run { showStatus(STATUS_WAITING); return }
            val connection = usb.openDevice(device) ?: run { showStatus(STATUS_WAITING); return }
            val serial = driver.ports.firstOrNull() ?: run { connection.close(); showStatus(STATUS_WAITING); return }
            manager?.stop()
            try { port?.close() } catch (_: Exception) { }
            serial.open(connection)
            serial.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            serial.dtr = true
            serial.rts = true
            synchronized(buffer) { buffer.setLength(0) }
            port = serial
            manager = SerialInputOutputManager(serial, this).also { io.execute(it) }
            showStatus(STATUS_CONNECTED)
        } catch (_: Exception) {
            disconnect()
        }
    }

    @Synchronized private fun disconnect() {
        try { manager?.stop() } catch (_: Exception) { }
        manager = null
        try { port?.close() } catch (_: Exception) { }
        port = null
        synchronized(buffer) { buffer.setLength(0) }
        showStatus(STATUS_WAITING)
    }

    private fun showStatus(status: String) {
        android.os.Handler(android.os.Looper.getMainLooper()).post { onStatus(status) }
    }

    override fun onNewData(data: ByteArray) {
        synchronized(buffer) {
            buffer.append(String(data, StandardCharsets.UTF_8))
            while (true) {
                val delimiter = (0 until buffer.length).firstOrNull { buffer[it] == '\n' || buffer[it] == '\r' } ?: break
                val line = buffer.substring(0, delimiter).trim()
                buffer.delete(0, delimiter + 1)
                if (line.isEmpty()) continue
                android.os.Handler(android.os.Looper.getMainLooper()).post { onLine(line) }
                if (line.startsWith("START", ignoreCase = true)) {
                    val weight = Regex("^START:(.+)$", RegexOption.IGNORE_CASE)
                        .find(line)?.groupValues?.getOrNull(1)?.trim()?.toDoubleOrNull()
                    onStart(weight)
                }
            }
        }
    }

    override fun onRunError(e: Exception) {
        disconnect()
    }

    fun sendVerdict(pass: Boolean) {
        try {
            port?.write((if (pass) "SERVO_PASS\n" else "SERVO_REJECT\n").toByteArray(StandardCharsets.US_ASCII), 1000)
        } catch (_: Exception) { }
    }

    fun close() {
        disconnect()
        if (receiverRegistered) try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        receiverRegistered = false
        io.shutdownNow()
    }
}
