package com.tellex.pos.print

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID

/** Where to send bytes: a network printer (address:port) or a paired Bluetooth printer (address = MAC). */
data class PrinterTarget(val name: String, val connection: String, val address: String, val port: Int = 9100)

class PrinterException(val userMessageEn: String, val userMessageHi: String, cause: Throwable? = null) : IOException(userMessageEn, cause)

object Transports {
    private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

    suspend fun send(ctx: Context, p: PrinterTarget, data: ByteArray) = withContext(Dispatchers.IO) {
        when (p.connection) {
            "NETWORK" -> sendTcp(p, data)
            "BLUETOOTH" -> sendBt(ctx, p, data)
            else -> throw PrinterException("Printer '${p.name}' is printed by the Windows print helper, not this device.", "प्रिंटर '${p.name}' Windows प्रिंट हेल्पर से छपता है, इस डिवाइस से नहीं।")
        }
    }

    private fun sendTcp(p: PrinterTarget, data: ByteArray) {
        try {
            Socket().use { s ->
                s.connect(InetSocketAddress(p.address, p.port), 5000)
                s.soTimeout = 15000
                s.getOutputStream().apply { write(data); flush() }
                Thread.sleep(200)
            }
        } catch (e: Exception) {
            throw PrinterException("Printer '${p.name}' not reachable. Check it is ON and on the same WiFi.", "प्रिंटर '${p.name}' से जुड़ नहीं पाए। देखें कि प्रिंटर चालू है और उसी WiFi पर है।", e)
        }
    }

    fun hasBtPermission(ctx: Context) = Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    @SuppressLint("MissingPermission")
    fun pairedDevices(ctx: Context): List<Pair<String, String>> {
        if (!hasBtPermission(ctx)) return emptyList()
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
        return try { adapter.bondedDevices.map { (it.name ?: "Printer") to it.address } } catch (e: SecurityException) { emptyList() }
    }

    @SuppressLint("MissingPermission")
    private fun sendBt(ctx: Context, p: PrinterTarget, data: ByteArray) {
        if (!hasBtPermission(ctx)) throw PrinterException("Allow Bluetooth permission for printing.", "प्रिंट के लिए ब्लूटूथ की अनुमति दें।")
        val adapter = ctx.getSystemService(BluetoothManager::class.java)?.adapter
            ?: throw PrinterException("This device has no Bluetooth.", "इस डिवाइस में ब्लूटूथ नहीं है।")
        if (!adapter.isEnabled) throw PrinterException("Bluetooth is OFF. Please turn it ON.", "ब्लूटूथ बंद है। कृपया चालू करें।")
        var socket: BluetoothSocket? = null
        try {
            val dev = adapter.getRemoteDevice(p.address)
            try { adapter.cancelDiscovery() } catch (_: SecurityException) {}
            socket = try {
                dev.createRfcommSocketToServiceRecord(SPP).also { it.connect() }
            } catch (e: IOException) {
                try { socket?.close() } catch (_: IOException) {}
                dev.createInsecureRfcommSocketToServiceRecord(SPP).also { it.connect() }
            }
            val os = socket!!.outputStream
            // write in slices so slow printers' buffers don't overflow
            var off = 0
            while (off < data.size) {
                val n = minOf(2048, data.size - off)
                os.write(data, off, n); os.flush()
                off += n
                Thread.sleep(25)
            }
            Thread.sleep(300)
        } catch (e: PrinterException) {
            throw e
        } catch (e: Exception) {
            throw PrinterException("Printer '${p.name}' not connected. Check printer is ON and paired.", "प्रिंटर '${p.name}' जुड़ा नहीं है। देखें कि प्रिंटर चालू है और पेयर है।", e)
        } finally {
            try { socket?.close() } catch (_: IOException) {}
        }
    }
}
