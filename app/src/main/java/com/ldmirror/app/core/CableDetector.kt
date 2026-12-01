package com.ldmirror.app.core

import android.content.Context
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * Os cabos LD39 / LD29 existem em variantes diferentes. Detecta as três formas conhecidas:
 *  1. AOA      – o cabo é host USB e coloca o celular em "modo acessório"
 *  2. USB_DEV  – o celular é host (OTG) e o cabo aparece como dispositivo USB
 *  3. NETWORK  – o cabo cria uma rede pela "Ancoragem USB" (RNDIS/NCM)
 */
object CableDetector {
    enum class Kind { AOA, USB_DEVICE, NETWORK, NONE }

    class Result(
        val kind: Kind,
        val name: String,
        val accessory: UsbAccessory? = null,
        val device: UsbDevice? = null,
        val localIp: String? = null,
        val iface: String? = null,
    )

    private val TETHER_IFACE = Regex("^(rndis|usb|ncm|eth|ecm|rmnet_usb|bt-pan).*")

    fun detect(ctx: Context): Result {
        val usb = ctx.getSystemService(UsbManager::class.java)
        usb.accessoryList?.firstOrNull()?.let { a ->
            val n = listOfNotNull(a.manufacturer, a.model).joinToString(" ").ifBlank { "Cabo USB" }
            return Result(Kind.AOA, n, accessory = a)
        }
        candidateDevice(ctx, usb)?.let { d ->
            val n = (runCatching { d.productName }.getOrNull() ?: "USB %04X:%04X".format(d.vendorId, d.productId))
            return Result(Kind.USB_DEVICE, n, device = d)
        }
        tetherInterface()?.let { (iface, ip) ->
            return Result(Kind.NETWORK, "Rede USB ($iface)", localIp = ip, iface = iface)
        }
        return Result(Kind.NONE, "")
    }

    /** Classes de periféricos comuns em hubs OTG: nunca são o cabo. */
    private val PERIPHERAL_CLASSES = setOf(
        UsbConstants.USB_CLASS_AUDIO, UsbConstants.USB_CLASS_HID, UsbConstants.USB_CLASS_PRINTER,
        UsbConstants.USB_CLASS_MASS_STORAGE, UsbConstants.USB_CLASS_HUB, UsbConstants.USB_CLASS_CSCID,
        UsbConstants.USB_CLASS_VIDEO, UsbConstants.USB_CLASS_WIRELESS_CONTROLLER,
        UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA, UsbConstants.USB_CLASS_STILL_IMAGE,
        UsbConstants.USB_CLASS_CONTENT_SEC,
    )

    fun deviceId(d: UsbDevice) = "%04X:%04X".format(d.vendorId, d.productId)

    fun deviceLabel(d: UsbDevice): String {
        val n = listOfNotNull(runCatching { d.manufacturerName }.getOrNull(), runCatching { d.productName }.getOrNull())
            .joinToString(" ").ifBlank { "Dispositivo USB" }
        return "$n (${deviceId(d)})"
    }

    /** Interface que pode receber o vídeo: não é periférico e tem endpoint bulk OUT. */
    fun videoInterface(d: UsbDevice): Int {
        for (i in 0 until d.interfaceCount) {
            val itf = d.getInterface(i)
            if (itf.interfaceClass in PERIPHERAL_CLASSES) continue
            // Controles estilo Xbox usam classe 0xFF subclasse 0x5D/0x47: são controles, não o cabo
            if (itf.interfaceClass == 0xFF && itf.interfaceSubclass in setOf(0x5D, 0x47)) continue
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_OUT) return i
            }
        }
        return -1
    }

    /** Pontua dispositivos: classe do fabricante (0xFF) com bulk IN+OUT é o perfil típico de cabo HDMI. */
    private fun score(d: UsbDevice): Int {
        if (HostTransport.isOneBitDevice(d) || HostTransport.isAppleMode(d)) return 100
        // adaptadores de rede USB (ex.: Realtek 8152) têm interface CDC: são periféricos
        if ((0 until d.interfaceCount).any { d.getInterface(it).interfaceClass in setOf(UsbConstants.USB_CLASS_COMM, UsbConstants.USB_CLASS_CDC_DATA) }) return -1
        val i = videoInterface(d)
        if (i < 0) return -1
        val itf = d.getInterface(i)
        var s = 1
        if (itf.interfaceClass == 0xFF) s += 10
        if (d.deviceClass == 0xFF || d.deviceClass == 0) s += 1
        if ((0 until itf.endpointCount).any { itf.getEndpoint(it).let { ep -> ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.direction == UsbConstants.USB_DIR_IN } }) s += 2
        return s
    }

    /** Todos os candidatos a cabo, do mais provável ao menos provável (periféricos ficam de fora). */
    fun candidates(usb: UsbManager): List<UsbDevice> =
        usb.deviceList.values.map { it to score(it) }.filter { it.second > 0 }.sortedByDescending { it.second }.map { it.first }

    /** Usa o dispositivo escolhido pelo usuário; senão o mais provável. */
    fun candidateDevice(ctx: Context, usb: UsbManager): UsbDevice? {
        val list = candidates(usb)
        val chosen = Presets.prefs(ctx).getString("usb_device_id", "").orEmpty()
        return list.firstOrNull { deviceId(it) == chosen } ?: list.firstOrNull()
    }

    fun tetherInterface(): Pair<String, String>? = runCatching {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
            .filter { it.isUp && !it.isLoopback && TETHER_IFACE.matches(it.name) }
            .firstNotNullOfOrNull { ni ->
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()?.let { ni.name to it.hostAddress!! }
            }
    }.getOrNull()

    fun describeAll(ctx: Context): String {
        val usb = ctx.getSystemService(UsbManager::class.java)
        val sb = StringBuilder()
        sb.append("-- Modo acessório (AOA) --\n")
        val acc = usb.accessoryList
        if (acc.isNullOrEmpty()) sb.append("nenhum\n")
        acc?.forEach { a ->
            sb.append("Fabricante: ${a.manufacturer}\nModelo: ${a.model}\nDescrição: ${a.description}\n")
            sb.append("Versão: ${a.version}\nURI: ${a.uri}\nPermissão: ${usb.hasPermission(a)}\n")
        }
        sb.append("-- Dispositivos USB (OTG) --\n")
        if (usb.deviceList.isEmpty()) sb.append("nenhum\n")
        usb.deviceList.values.forEach { d ->
            val role = if (videoInterface(d) >= 0) "CANDIDATO A CABO" else "periférico"
            sb.append("%s classe %d permissão=%s → %s\n".format(deviceLabel(d), d.deviceClass, usb.hasPermission(d), role))
            for (i in 0 until d.interfaceCount) {
                val itf = d.getInterface(i)
                sb.append("  if$i classe=${itf.interfaceClass}/${itf.interfaceSubclass}/${itf.interfaceProtocol} eps=")
                for (e in 0 until itf.endpointCount) {
                    val ep = itf.getEndpoint(e)
                    sb.append("%02X(%s,%d) ".format(ep.address, if (ep.type == 2) "bulk" else ep.type.toString(), ep.maxPacketSize))
                }
                sb.append('\n')
            }
        }
        sb.append("-- Interfaces de rede --\n")
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }.forEach { ni ->
                val ips = ni.inetAddresses.toList().filterIsInstance<Inet4Address>().joinToString { it.hostAddress ?: "" }
                sb.append("${ni.name}: ${ips.ifBlank { "(sem IPv4)" }}\n")
            }
        }
        return sb.toString()
    }
}
