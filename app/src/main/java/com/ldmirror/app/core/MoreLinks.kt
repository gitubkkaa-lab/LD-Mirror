package com.ldmirror.app.core

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.channels.Channels

/** Cabo que aparece como dispositivo USB (celular em modo host/OTG): envia pelo endpoint bulk OUT. */
class UsbDeviceLink(usb: UsbManager, device: UsbDevice, override val name: String) : Link {
    private val conn: UsbDeviceConnection
    private val itf: UsbInterface
    private val out: UsbEndpoint
    private val tmp = ByteArray(16384)

    val deviceName: String = device.deviceName

    init {
        val idx = CableDetector.videoInterface(device)
        if (idx < 0) throw IOException("Este dispositivo USB é um periférico, não o cabo")
        val f = device.getInterface(idx)
        var ep: UsbEndpoint? = null
        for (e in 0 until f.endpointCount) {
            val x = f.getEndpoint(e)
            if (x.type == UsbConstants.USB_ENDPOINT_XFER_BULK && x.direction == UsbConstants.USB_DIR_OUT) { ep = x; break }
        }
        conn = usb.openDevice(device) ?: throw IOException("Não foi possível abrir o dispositivo USB")
        // só força (desconecta driver do sistema) em interface de fabricante; periféricos nunca chegam aqui
        if (!conn.claimInterface(f, false) && !conn.claimInterface(f, f.interfaceClass == 0xFF)) {
            conn.close(); throw IOException("Interface USB ocupada por outro app")
        }
        itf = f; out = ep!!
        AppLog.i("USB OTG: ${CableDetector.deviceLabel(device)} interface ${f.id}, endpoint %02X, pacote ${ep.maxPacketSize}".format(ep.address))
    }

    override fun write(buf: ByteBuffer, chunk: Int) {
        val step = if (chunk in 1..16384) chunk else 16384
        if (buf.hasArray()) {
            // cópia zero: bulkTransfer direto do array do quadro
            val arr = buf.array()
            while (buf.hasRemaining()) {
                val n = minOf(step, buf.remaining())
                if (conn.bulkTransfer(out, arr, buf.arrayOffset() + buf.position(), n, 500) < 0)
                    throw IOException("Falha na transferência USB")
                buf.position(buf.position() + n)
            }
            return
        }
        while (buf.hasRemaining()) {
            val n = minOf(step, buf.remaining())
            buf.get(tmp, 0, n)
            if (conn.bulkTransfer(out, tmp, n, 500) < 0) throw IOException("Falha na transferência USB")
        }
    }

    override fun close() {
        runCatching { conn.releaseInterface(itf) }
        runCatching { conn.close() }
    }
}

/** Cabo em rede pela Ancoragem USB: TCP sem algoritmo de Nagle e buffer pequeno (sem atraso acumulado). */
class TcpLink(host: String, port: Int) : Link {
    override val name = "Rede USB $host:$port"
    private val socket = Socket().apply {
        tcpNoDelay = true
        sendBufferSize = 256 * 1024
        trafficClass = 0x10 // IPTOS_LOWDELAY
        connect(InetSocketAddress(host, port), 3000)
    }
    private val ch = Channels.newChannel(socket.getOutputStream())

    override fun write(buf: ByteBuffer, chunk: Int) {
        while (buf.hasRemaining()) ch.write(buf)
    }

    override fun close() { runCatching { socket.close() } }
}
