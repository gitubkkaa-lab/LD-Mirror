package com.ldmirror.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Lê fluxos H.264 gerados pelo FFmpeg (arquivos .h264 em SPS_TEST_DIR), reescreve o SPS e grava
 * arquivos .fixed.h264 (e .novui.fixed.h264, a partir de um SPS sem VUI) para o FFmpeg decodificar.
 */
class SpsFixerTest {
    @Test fun fixRealStreams() {
        val dir = System.getenv("SPS_TEST_DIR")?.let(::File)
        assumeTrue("SPS_TEST_DIR não definido", dir != null && dir.isDirectory)
        val files = dir!!.listFiles { f -> f.name.endsWith(".h264") && !f.name.contains(".fixed") }!!
        assertTrue(files.isNotEmpty())
        for (f in files) {
            val data = f.readBytes()
            val sps = firstSps(data)
            val before = SpsFixer.parse(sps)!!
            val fixedStream = SpsFixer.fixAnnexB(data) ?: data
            val after = SpsFixer.parse(firstSps(fixedStream))!!
            println("${f.name}: ${before.width}x${before.height} p${before.profile} refs=${before.refFrames} " +
                "restr=${before.hadRestriction}/${before.reorder} -> restr=${after.hadRestriction}/${after.reorder}/${after.decBuffering}")
            assertEquals(before.width, after.width); assertEquals(before.height, after.height)
            assertEquals(0, after.reorder)
            File(dir, f.name.replace(".h264", ".fixed.h264")).writeBytes(fixedStream)

            // caso Qualcomm: SPS sem VUI
            val noVui = SpsFixer.withoutVui(sps)
            assertNotNull(noVui)
            val p = SpsFixer.parse(noVui!!)!!
            assertEquals(false, p.hadRestriction)
            val streamNoVui = replaceSps(data, noVui)
            File(dir, f.name.replace(".h264", ".novui.h264")).writeBytes(streamNoVui)
            val fixedNoVui = SpsFixer.fixAnnexB(streamNoVui)
            assertNotNull("SPS sem VUI deveria ser reescrito", fixedNoVui)
            val q = SpsFixer.parse(firstSps(fixedNoVui!!))!!
            assertEquals(before.width, q.width); assertEquals(before.height, q.height); assertEquals(0, q.reorder)
            File(dir, f.name.replace(".h264", ".novui.fixed.h264")).writeBytes(fixedNoVui)
        }
    }

    private fun nals(b: ByteArray): List<IntArray> {
        val st = ArrayList<Int>(); var i = 0
        while (i + 3 <= b.size) { if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { st.add(i + 3); i += 3 } else i++ }
        return st.indices.map { k ->
            var e = if (k + 1 < st.size) st[k + 1] - 3 else b.size
            if (k + 1 < st.size && b[e - 1].toInt() == 0) e--
            intArrayOf(st[k], e)
        }
    }
    private fun firstSps(b: ByteArray): ByteArray = nals(b).first { (b[it[0]].toInt() and 0x1F) == 7 }.let { b.copyOfRange(it[0], it[1]) }
    private fun replaceSps(b: ByteArray, sps: ByteArray): ByteArray {
        val o = java.io.ByteArrayOutputStream()
        for (n in nals(b)) { o.write(byteArrayOf(0, 0, 0, 1)); if ((b[n[0]].toInt() and 0x1F) == 7) o.write(sps) else o.write(b, n[0], n[1] - n[0]) }
        return o.toByteArray()
    }
}
