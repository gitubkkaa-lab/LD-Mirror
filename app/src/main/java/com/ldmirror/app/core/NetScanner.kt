package com.ldmirror.app.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Procura o cabo na rede da Ancoragem USB: portas comuns de receptores de tela + SSDP. */
object NetScanner {
    val PORTS = intArrayOf(7236, 7000, 7100, 7250, 8008, 8009, 554, 80, 8080, 5000, 6000, 8000, 8888, 9999, 50000)

    fun scan(localIp: String, log: (String) -> Unit): List<Pair<String, Int>> {
        val prefix = localIp.substringBeforeLast('.')
        val found = Collections.synchronizedList(ArrayList<Pair<String, Int>>())
        log("Procurando em $prefix.1-254 (portas ${PORTS.joinToString()})…")
        val pool = Executors.newFixedThreadPool(32)
        for (h in 1..254) {
            val host = "$prefix.$h"
            if (host == localIp) continue
            pool.execute {
                for (p in PORTS) {
                    try {
                        Socket().use { it.connect(InetSocketAddress(host, p), 250) }
                        found.add(host to p)
                        log("ABERTA: $host:$p")
                    } catch (_: Exception) {}
                }
            }
        }
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)
        ssdp(localIp, log)
        log("Busca concluída: ${found.size} porta(s) aberta(s).")
        return found
    }

    private fun ssdp(localIp: String, log: (String) -> Unit) {
        runCatching {
            DatagramSocket(InetSocketAddress(InetAddress.getByName(localIp), 0)).use { s ->
                s.soTimeout = 1500
                val msg = "M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\nMX: 1\r\nST: ssdp:all\r\n\r\n".toByteArray()
                s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900))
                val buf = ByteArray(2048)
                repeat(8) {
                    val pk = DatagramPacket(buf, buf.size)
                    s.receive(pk)
                    val txt = String(pk.data, 0, pk.length).lines()
                        .filter { it.startsWith("SERVER", true) || it.startsWith("LOCATION", true) || it.startsWith("ST:", true) }
                    log("SSDP ${pk.address.hostAddress}: ${txt.joinToString(" | ")}")
                }
            }
        }
    }
}
