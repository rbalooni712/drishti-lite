package com.drishti.lite.core

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat

/**
 * Finds the HackRF on the USB bus, asks Android for permission and opens it.
 * The returned [UsbDeviceConnection] must stay open while native code uses
 * its file descriptor.
 */
class HackRfUsb(private val ctx: Context) {

    private val usbManager = ctx.getSystemService(Context.USB_SERVICE) as UsbManager

    fun findDevice(): UsbDevice? = findDevices().firstOrNull()

    /**
     * Every attached HackRF, in a stable order.
     *
     * Sorted by device name so the same physical radio keeps the same index
     * across reconnections - which matters because the operator tells the app
     * which one carries the 2.4 GHz antenna and which the 5.8, and that
     * assignment would be worthless if the order shuffled on every replug.
     *
     * Previously this was firstOrNull(), so a second radio on the hub was
     * found and then silently ignored.
     */
    fun findDevices(): List<UsbDevice> =
        usbManager.deviceList.values
            .filter { it.vendorId == HACKRF_VID && it.productId == HACKRF_PID }
            .sortedBy { it.deviceName }

    fun hasPermission(dev: UsbDevice): Boolean = usbManager.hasPermission(dev)

    fun requestPermission(dev: UsbDevice, onResult: (Boolean) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != ACTION_USB_PERMISSION) return
                runCatching { ctx.unregisterReceiver(this) }
                val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                onResult(granted && usbManager.hasPermission(dev))
            }
        }
        ContextCompat.registerReceiver(
            ctx, receiver, IntentFilter(ACTION_USB_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // Explicit (package-scoped) intent; must be MUTABLE so the system can add the result extras.
        val intent = Intent(ACTION_USB_PERMISSION).setPackage(ctx.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(ctx, 0, intent, flags)
        usbManager.requestPermission(dev, pi)
    }

    fun open(dev: UsbDevice): UsbDeviceConnection? = usbManager.openDevice(dev)

    /** Calls [onDetached] when a HackRF is unplugged. Returns the receiver so it can be unregistered. */
    fun watchDetach(onDetached: () -> Unit): BroadcastReceiver {
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != UsbManager.ACTION_USB_DEVICE_DETACHED) return
                val d = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                if (d == null || (d.vendorId == HACKRF_VID && d.productId == HACKRF_PID)) onDetached()
            }
        }
        ContextCompat.registerReceiver(
            ctx, r, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        return r
    }

    companion object {
        const val HACKRF_VID = 0x1d50
        const val HACKRF_PID = 0x6089 // HackRF One (also PortaPack in HackRF mode)
        private const val ACTION_USB_PERMISSION = "com.drishti.lite.USB_PERMISSION"
    }
}
