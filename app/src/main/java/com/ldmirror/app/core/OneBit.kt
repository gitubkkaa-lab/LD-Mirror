package com.ldmirror.app.core

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Protocolo dos cabos LD39 / LD29 (acessório USB "onebit" / "sagetech.onebit.onlymirror"),
 * versão 2, inteiro em little-endian. Cada pacote:
 *
 *   u32 tamanho total | 4 bytes canal (ASCII invertido: "SYNC"→"CNYS") | u32 magic | u32 valor | dados
 *
 * Fluxo:
 *   1. o cabo manda batimentos de 4 bytes → devolvemos o mesmo pacote (eco)
 *   2. cabo: SYNC                     → respondemos SYNC versão 2 (valor = magic recebido)
 *   3. cabo: LIVE                     → respondemos LIVE (valor = magic recebido)
 *   4. cabo: MIRR + "STAR" (w,h,bitrate,fps; -1 = padrão do app)
 *                                     → respondemos MIRR + "STAR" com resolução/bitrate do vídeo
 *   5. vídeo: MIRR + "VDAT" + u32 timestamp + u32 ângulo + u32 tamanho + H.264 Annex-B
 *      (o primeiro pacote é SPS+PPS)
 * Canal APP: troca de informações (SyncInfo / LiveInfo / ScreenInfo) a cada 2 s.
 */
/** Meio físico: o celular como acessório (AOA) ou como host USB (cabo aparece como 18D1:2D04). */
interface OneBitTransport {
    /** Lê um pacote; retorna bytes lidos, 0 se nada chegou no tempo limite, -1 se fechou. */
    fun read(buf: ByteArray): Int
    fun write(b: ByteArray, off: Int, len: Int)
    fun close()
    /** AOA: o batimento é devolvido igual. Host: responde 4 bytes zerados (como o app original). */
    val echoHeartbeat: Boolean
    /** AOA: o app original ignora dados antes do primeiro batimento. */
    val waitFirstHeartbeat: Boolean
}

class AoaTransport(private val pfd: ParcelFileDescriptor) : OneBitTransport {
    private val out = FileOutputStream(pfd.fileDescriptor)
    private val input = FileInputStream(pfd.fileDescriptor)
    override val echoHeartbeat = true
    override val waitFirstHeartbeat = true
    override fun read(buf: ByteArray) = input.read(buf, 0, buf.size)
    override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); out.flush() }
    override fun close() { try { pfd.close() } catch (_: IOException) {} }
}

class HostTransport(usb: UsbManager, device: UsbDevice) : OneBitTransport {
    private val conn: UsbDeviceConnection = usb.openDevice(device) ?: throw IOException("Não foi possível abrir o cabo USB")
    private val itf: UsbInterface
    private val epIn: UsbEndpoint
    private val epOut: UsbEndpoint
    override val echoHeartbeat = false
    override val waitFirstHeartbeat = false

    init {
        var found: UsbInterface? = null
        for (i in 0 until device.interfaceCount) {
            val f = device.getInterface(i)
            if (f.interfaceClass == UsbConstants.USB_CLASS_VENDOR_SPEC && f.endpointCount >= 2) { found = f; break }
        }
        val f = found ?: run { conn.close(); throw IOException("Cabo sem interface de dados") }
        if (!conn.claimInterface(f, true)) { conn.close(); throw IOException("Não foi possível reservar a interface do cabo") }
        val e0 = f.getEndpoint(0); val e1 = f.getEndpoint(1)
        if (e0.direction == UsbConstants.USB_DIR_IN) { epIn = e0; epOut = e1 } else { epIn = e1; epOut = e0 }
        itf = f
        AppLog.i("onebit host: interface ${f.id}, IN %02X, OUT %02X".format(epIn.address, epOut.address))
    }

    override fun read(buf: ByteArray): Int {
        val n = conn.bulkTransfer(epIn, buf, 0, minOf(buf.size, 16384), 1000)
        return if (n < 0) 0 else n   // timeout ou erro momentâneo: tenta de novo
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var o = off; var rem = len
        var fails = 0
        while (rem > 0) {
            // Blocos de 16 KB, como o app original: o cabo (ou o controlador USB do celular)
            // recusa transferências maiores (-1) — testado no Moto G84 + LD39.
            val n = minOf(rem, MAX_XFER)
            val r = conn.bulkTransfer(epOut, b, o, n, 1000)
            if (r > 0) {
                // envio parcial: continua de onde parou (reenviar o bloco inteiro duplicaria bytes
                // e corromperia o vídeo → tela verde)
                o += r; rem -= r; fails = 0
            } else if (++fails > 2) {
                throw IOException("Envio USB falhou ($r)")
            }
        }
        if (len % 512 == 0) conn.bulkTransfer(epOut, b, off, 0, 1000) // pacote vazio de término
    }

    override fun close() {
        runCatching { conn.releaseInterface(itf) }
        runCatching { conn.close() }
    }

    companion object {
        private const val MAX_XFER = 16384
        /** Cabo em modo "Android accessory" visto pelo lado host: Google 18D1:2D00..2D05. */
        fun isOneBitDevice(d: UsbDevice) = d.vendorId == 0x18D1 && d.productId in 0x2D00..0x2D05
        /** Variante que aparece como Apple 05AC:12AD e precisa de um comando para trocar de modo. */
        fun isAppleMode(d: UsbDevice) = d.vendorId == 0x05AC && d.productId == 0x12AD

        fun switchFromAppleMode(usb: UsbManager, d: UsbDevice) {
            val c = usb.openDevice(d) ?: return
            AppLog.i("onebit: trocando o cabo do modo Apple para o modo Android")
            c.controlTransfer(0x61, 0x51, 0, 0, null, 0, 1000)
            Thread.sleep(500)
            c.close()
        }
    }
}

class OneBitLink(
    private val io: OneBitTransport,
    override val name: String,
    private val screenInfo: () -> IntArray,   // [larguraAtual, alturaAtual, ângulo, ladoMaior, ladoMenor]
) : Link {

    class StartRequest(val w: Int, val h: Int, val bitrate: Int, val fps: Int)

    private val writeLock = Any()
    private var videoTmp = ByteArray(256 * 1024)
    private var lastHexNs = 0L
    private val zero4 = ByteArray(4)
    @Volatile private var open = true
    private val rnd = Random()
    private val ssid = rnd.nextInt() and 0xFFFF0000.toInt()
    private var magicSeq = rnd.nextInt()
    private val liveSsid = rnd.nextInt()

    @Volatile var startRequest: StartRequest? = null
        private set
    private val startLatch = CountDownLatch(1)
    /** Chamado quando o cabo pede (de novo) o espelhamento com o app já transmitindo. */
    @Volatile var onRestartRequested: (() -> Unit)? = null
    @Volatile var syncVersion = -1
        private set

    private var appTimer: Thread? = null
    /** Desejado: tela cheia (o cabo estica) ou proporção original. Reaplicado se o cabo divergir. */
    @Volatile var fullScreen = false
        set(v) {
            if (field == v) return            // só manda quando muda de verdade (cada comando = tela verde no cabo)
            field = v
            runCatching { if (appTimer != null) sendFullScreen() }
        }

    /** Nível (0 SD, 1 HD, 2 FHD) e qualidade (0..3) que o modo escolhido quer no cabo. */
    @Volatile var desiredLevel = -1
    @Volatile var desiredQuality = 0

    private var lastFsFixNs = 0L

    // ---------- resolução de saída do cabo para a TV (HDMI) ----------
    /** Índice desejado (0=720p60, 1=720p50, 2=1080p24, 3=1080p50, 4=1080p60, 5..8=4K); -1 = não mexe. */
    @Volatile var desiredTvRes = -1
        set(v) { field = v; lastResFixNs = 0L; if (appTimer != null && v >= 0) runCatching { sendTvRes() } }
    private var lastResFixNs = 0L

    private fun sendTvRes() {
        val i = desiredTvRes
        if (i < 0) return
        sendApp(byteArrayOf(14, i.toByte()))   // MSG_SET_RESOLUTION
        AppLog.i("onebit: resolução da TV → ${TV_RES_NAMES.getOrElse(i) { "#$i" }}")
    }

    /** Guarda o nível desejado (só informativo: este cabo reage mal ao comando de definição). */
    fun setDefinition(level: Int, quality: Int) {
        desiredLevel = level; desiredQuality = quality
    }

    private fun sendDefinition() {
        if (desiredLevel < 0) return
        sendApp(byteArrayOf(42, desiredLevel.toByte(), desiredQuality.toByte()))   // MSG_SET_MIRROR_MODE
        AppLog.i("onebit: definição do cabo → ${arrayOf("SD 576p", "HD 720p", "FHD 1080p")[desiredLevel]}, qualidade $desiredQuality")
    }

    private fun sendFullScreen() {
        sendApp(byteArrayOf(44, if (fullScreen) 1 else 0))   // MSG_SET_FULL_SCREEN_MODE
        AppLog.i("onebit: tela cheia do cabo ${if (fullScreen) "ligada" else "desligada"}")
    }

    private val reader = Thread({
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY)
        readLoop()
    }, "usb-rx").apply { isDaemon = true }

    fun start() { reader.start(); watchdog.start() }

    /** Espera o cabo pedir o espelhamento (STAR). */
    fun awaitStart(ms: Long): StartRequest? {
        startLatch.await(ms, TimeUnit.MILLISECONDS)
        return startRequest
    }

    /**
     * O cabo ainda está na sessão anterior (manda batimentos, mas não pede o espelhamento).
     * Retoma como o app original faz ao reiniciar o vídeo: manda a resposta STAR por conta
     * própria e começa a transmitir.
     */
    fun resumeWithoutHandshake() {
        if (startRequest != null) return
        AppLog.i("onebit: cabo ainda na sessão anterior; retomando sem novo handshake")
        startRequest = StartRequest(-1, -1, -1, -1)
        startLatch.countDown()
        if (appTimer == null) startAppTimer()
    }

    fun nextMagic(): Int = (magicSeq++ and 0xFFFF) or ssid

    // ------------------------------------------------------------ recepção
    /** Chamado uma única vez quando o cabo some ou para de responder (a sessão tenta reconectar). */
    @Volatile var onLost: ((String) -> Unit)? = null
    @Volatile private var lastRxNs = System.nanoTime()
    @Volatile private var lostSignaled = false
    @Volatile var heartbeatSeen = false
        private set
    val isAlive get() = open && !lostSignaled

    private fun signalLost(reason: String) {
        if (!open || lostSignaled) return
        lostSignaled = true
        AppLog.i("onebit: conexão perdida: $reason")
        onLost?.invoke(reason)
    }

    /** O cabo manda batimentos o tempo todo; 4 s de silêncio = cabo travou ou reiniciou. */
    private val watchdog = Thread({
        while (open) {
            try { Thread.sleep(500) } catch (_: InterruptedException) { return@Thread }
            if (startRequest != null && System.nanoTime() - lastRxNs > 4_000_000_000L) signalLost("cabo parou de responder")
        }
    }, "onebit-watchdog").apply { isDaemon = true }

    private fun readLoop() {
        val buf = ByteArray(102400)
        var gotHeartbeat = false
        var errors = 0
        while (open) {
            val n = try { io.read(buf) } catch (e: IOException) {
                if (++errors > 20) { signalLost("leitura USB falhou (${e.message})"); return }
                try { Thread.sleep(50) } catch (_: InterruptedException) { return }
                continue
            }
            if (n < 0) { signalLost("cabo fechou a conexão"); return }
            if (n == 0) continue
            errors = 0
            lastRxNs = System.nanoTime()
            MirrorState.rxBytes.addAndGet(n.toLong())
            if (n == 4) {                       // batimento: responde imediatamente
                if (!gotHeartbeat) { gotHeartbeat = true; heartbeatSeen = true; AppLog.i("onebit: primeiro batimento recebido") }
                try {
                    if (io.echoHeartbeat) rawWrite(buf, 0, 4) else rawWrite(zero4, 0, 4)
                } catch (e: IOException) {
                    AppLog.i("onebit: resposta ao batimento falhou (${e.message}); tentando no próximo")
                }
                continue
            }
            if (io.waitFirstHeartbeat && !gotHeartbeat) continue // AOA: ignora antes do 1º batimento
            val now = System.nanoTime()
            if (now - lastHexNs > 1_000_000_000L) { lastHexNs = now; MirrorState.rxHex = hex(buf, minOf(n, 32)) }
            var off = 0
            while (off + 16 <= n) {
                val size = le32(buf, off)
                val len = if (size < 16 || off + size > n) n - off else size
                try {
                    handle(buf, off, len)
                } catch (t: Throwable) {
                    // pacote estranho: ignora só ele, a conexão continua
                    AppLog.i("onebit: pacote ignorado (${t.javaClass.simpleName}): ${hex(buf.copyOfRange(off, minOf(n, off + 24)), minOf(24, n - off))}")
                }
                if (len != size) break
                off += size
            }
        }
    }

    private fun handle(b: ByteArray, off: Int, len: Int) {
        val ch = token(b, off + 4)
        val magic = le32(b, off + 8)
        when (ch) {
            "SYNC" -> {
                syncVersion = le16(b, off + 16)
                AppLog.i("onebit: SYNC versão $syncVersion, vid ${le16(b, off + 20)}, pid ${le16(b, off + 22)}")
                val p = packet("SYNC", 12, value = magic)
                p.putShort(2).putShort(0).putShort(1).putShort(1).putInt(0)
                send(p)
                sendApp(byteArrayOf(1, 3, 0, 62, 0, 0, 0, 0, 0)) // SyncInfoReq: ver 3, app 62
            }
            "LIVE" -> {
                val p = packet("LIVE", 4, value = magic)
                p.putInt(liveSsid)
                send(p)
            }
            "MIRR" -> {
                val cmd = token(b, off + 16)
                if (cmd == "STAR" && len >= 32) {
                    val req = StartRequest(le16s(b, off + 20), le16s(b, off + 22), le32(b, off + 24), le32(b, off + 28))
                    AppLog.i("onebit: cabo pediu espelhamento ${req.w}x${req.h} bitrate ${req.bitrate} fps ${req.fps}")
                    val first = startRequest == null
                    startRequest = req
                    startLatch.countDown()
                    if (!first) onRestartRequested?.invoke()
                }
            }
            "APP_" -> {
                val dl = le32(b, off + 16)
                val type = if (dl >= 2) b[off + 21].toInt() and 0x7F else -1
                if (type == 55 && dl >= 6) {
                    // lista de resoluções que o cabo/TV aceitam: count + (w,h,fps,índice) por item
                    runCatching {
                        val base = off + 22
                        val count = le32(b, base).coerceIn(0, 16)
                        val list = (0 until count).map { k ->
                            val q = base + 4 + k * 8
                            intArrayOf(le16(b, q), le16(b, q + 2), le16(b, q + 4), le16(b, q + 6))
                        }
                        MirrorState.tvResList = list
                        AppLog.i("onebit: cabo aceita: " + list.joinToString { "${it[0]}x${it[1]}@${it[2]} (#${it[3]})" })
                    }
                }
                if (type == 1 && appTimer == null) {
                    AppLog.i("onebit: SyncInfo confirmado pelo cabo")
                    startAppTimer()
                    sendFullScreen()
                    sendApp(byteArrayOf(36))            // pede as informações do cabo (inclui a lista de resoluções)
                } else if (type == 0 && dl >= 7) {
                    // LiveInfo do cabo: bit 3 do 5º byte = tela cheia; corrige se o cabo estiver diferente
                    val cableFull = (b[off + 26].toInt() and 8) != 0
                    // corrige no máximo a cada 10 s, para não ficar reenviando
                    val now = System.nanoTime()
                    if (cableFull != fullScreen && now - lastFsFixNs > 10_000_000_000L) { lastFsFixNs = now; sendFullScreen() }
                    // 2º byte, bits 3-5: resolução de saída para a TV
                    val outIdx = (b[off + 23].toInt() shr 3) and 7
                    MirrorState.tvResIndex = outIdx
                    val want = desiredTvRes
                    if (want in 0..7 && outIdx != want && now - lastResFixNs > 15_000_000_000L) { lastResFixNs = now; sendTvRes() }
                }
            }
            "LOG_" -> {
                if (len > 20) {
                    val l = le32(b, off + 16).coerceIn(0, len - 20)
                    AppLog.i("cabo log: " + String(b, off + 20, l).trim())
                }
            }
            else -> AppLog.i("onebit: canal $ch (${len} bytes)")
        }
    }

    // ------------------------------------------------------------ envio de controle
    /** Resposta ao STAR: informa a resolução e bitrate reais do vídeo. */
    fun sendStartResponse(videoW: Int, videoH: Int, bitrate: Int) {
        val s = screenInfo()
        val p = packet("MIRR", 4 + 2 + 2 + 4 + 2 + 2 + 4 + 4 + 1 + 1 + 2 + 4)
        p.put(tok("STAR"))
        p.putShort(videoW.toShort()).putShort(videoH.toShort()).putInt(bitrate)
        p.putShort(s[3].toShort()).putShort(s[4].toShort())
        p.putInt(0)            // tipo de celular
        p.putInt(0)            // sem B-frames
        p.put(0).put(2).putShort(16).putInt(48000) // áudio (não usado)
        send(p)
        AppLog.i("onebit: resposta STAR ${videoW}x$videoH ${bitrate / 1000} kbps")
    }

    private fun startAppTimer() {
        appTimer = Thread({
            while (open) {
                try {
                    sendApp(byteArrayOf(0, 0, 0, 0, 0, 0))                 // LiveInfoReq
                    val s = screenInfo()
                    sendApp(byteArrayOf(10,                               // ScreenInfoReq
                        s[0].toByte(), (s[0] shr 8).toByte(), s[1].toByte(), (s[1] shr 8).toByte(),
                        s[2].toByte(), (s[2] shr 8).toByte()))
                    Thread.sleep(2000)
                } catch (_: InterruptedException) { return@Thread } catch (_: IOException) { return@Thread }
            }
        }, "onebit-app").apply { isDaemon = true; start() }
    }

    /** Mensagem de aplicação: [tamanho-1][tipo][campos] dentro do canal APP_. */
    private fun sendApp(typeAndFields: ByteArray) {
        val msg = ByteArray(typeAndFields.size + 1)
        msg[0] = (typeAndFields.size - 1).toByte()
        System.arraycopy(typeAndFields, 0, msg, 1, typeAndFields.size)
        val p = packet("APP_", 4 + msg.size)
        p.putInt(msg.size).put(msg)
        send(p)
    }

    private fun packet(channel: String, payload: Int, value: Int = 0): ByteBuffer {
        val p = ByteBuffer.allocate(16 + payload).order(ByteOrder.LITTLE_ENDIAN)
        p.putInt(16 + payload).put(tok(channel)).putInt(nextMagic()).putInt(value)
        return p
    }

    private fun send(p: ByteBuffer) = rawWrite(p.array(), 0, p.position())

    private fun rawWrite(b: ByteArray, off: Int, len: Int) {
        synchronized(writeLock) { io.write(b, off, len) }
    }

    // ------------------------------------------------------------ vídeo (Link)
    override fun write(buf: ByteBuffer, chunk: Int) {
        // pacote inteiro de uma vez, como o app original
        synchronized(writeLock) {
            val n = buf.remaining()
            if (buf.hasArray()) {
                // cópia zero: envia direto do array do quadro
                io.write(buf.array(), buf.arrayOffset() + buf.position(), n)
                buf.position(buf.limit())
                return
            }
            if (n > videoTmp.size) videoTmp = ByteArray(Integer.highestOneBit(n) shl 1) // cresce uma vez, reutiliza
            val tmp = videoTmp
            buf.get(tmp, 0, n)
            io.write(tmp, 0, n)
        }
    }

    override fun close() {
        open = false
        appTimer?.interrupt()
        watchdog.interrupt()
        startLatch.countDown()
        io.close()
    }

    companion object {
        val TV_RES_NAMES = arrayOf("720p 60 Hz", "720p 50 Hz", "1080p 24 Hz", "1080p 50 Hz", "1080p 60 Hz",
            "4K 24 Hz", "4K 25 Hz", "4K 30 Hz", "4096×2160 24 Hz")
        /** Frequência de cada saída (o fps do vídeo segue ela para o movimento ficar uniforme). */
        val TV_RES_HZ = intArrayOf(60, 50, 24, 50, 60, 24, 25, 30, 24)
        /** Tamanho do cabeçalho de vídeo (MIRR + VDAT). */
        const val VIDEO_HEADER = 32
        private val MIRR = tok("MIRR")
        private val VDAT = tok("VDAT")

        fun tok(s: String) = byteArrayOf(s[3].code.toByte(), s[2].code.toByte(), s[1].code.toByte(), s[0].code.toByte())
        fun token(b: ByteArray, o: Int) = String(charArrayOf(b[o + 3].toInt().toChar(), b[o + 2].toInt().toChar(), b[o + 1].toInt().toChar(), b[o].toInt().toChar()))
        fun le32(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8) or ((b[o + 2].toInt() and 255) shl 16) or ((b[o + 3].toInt() and 255) shl 24)
        fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 255) or ((b[o + 1].toInt() and 255) shl 8)
        fun le16s(b: ByteArray, o: Int) = le16(b, o).toShort().toInt()
        fun hex(b: ByteArray, n: Int) = buildString { for (i in 0 until n) append(String.format("%02X ", b[i])) }

        private fun putLE(b: ByteBuffer, at: Int, v: Int) {
            b.put(at, v.toByte()); b.put(at + 1, (v shr 8).toByte()); b.put(at + 2, (v shr 16).toByte()); b.put(at + 3, (v shr 24).toByte())
        }

        /** Escreve o cabeçalho MIRR/VDAT nos 32 bytes antes de [start]. Retorna o início do pacote. */
        fun writeVideoHeader(b: ByteBuffer, payloadStart: Int, payload: Int, magic: Int, angle: Int, timestampMs: Int): Int {
            val s = payloadStart - VIDEO_HEADER
            putLE(b, s, VIDEO_HEADER + payload)
            for (i in 0 until 4) b.put(s + 4 + i, MIRR[i])
            putLE(b, s + 8, magic)
            putLE(b, s + 12, 0)
            for (i in 0 until 4) b.put(s + 16 + i, VDAT[i])
            putLE(b, s + 20, timestampMs)
            putLE(b, s + 24, angle)
            putLE(b, s + 28, payload)
            return s
        }
    }
}
