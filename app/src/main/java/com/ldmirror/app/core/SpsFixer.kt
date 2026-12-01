package com.ldmirror.app.core

import java.io.ByteArrayOutputStream

/**
 * Reescreve o SPS do H.264 para o decodificador do cabo mostrar cada quadro IMEDIATAMENTE.
 *
 * Sem "bitstream_restriction" no VUI, muitos decodificadores de hardware seguram vários quadros
 * (até o tamanho do DPB) antes de exibir, esperando uma possível reordenação — dezenas de ms
 * de atraso que aparecem como "câmera/mouse atrasados". Declarando max_num_reorder_frames = 0 e
 * max_dec_frame_buffering = nº de referências (como fazem apps de streaming de jogos), o
 * decodificador libera cada quadro assim que termina de decodificar.
 *
 * Seguro: se o SPS tiver algo que este parser não cobre (ex.: matrizes de quantização), ou se a
 * verificação do SPS reescrito não bater com o original, devolve o SPS original sem mudança.
 */
object SpsFixer {

    class Info(val width: Int, val height: Int, val profile: Int, val refFrames: Int,
               val hadRestriction: Boolean, val reorder: Int, val decBuffering: Int)

    // ------------------------------------------------------------------ API
    /** Procura SPS (NAL 7) num trecho Annex-B e devolve o trecho com o SPS reescrito (ou null se nada mudou). */
    fun fixAnnexB(data: ByteArray, off: Int = 0, len: Int = data.size - off): ByteArray? {
        val nals = splitAnnexB(data, off, len)
        if (nals.none { (data[it.first].toInt() and 0x1F) == 7 }) return null
        val out = ByteArrayOutputStream(len + 16)
        var changed = false
        for ((s, e) in nals) {
            out.write(byteArrayOf(0, 0, 0, 1))
            if ((data[s].toInt() and 0x1F) == 7) {
                val fixed = fixSpsNal(data.copyOfRange(s, e))
                if (fixed != null) { out.write(fixed); changed = true; continue }
            }
            out.write(data, s, e - s)
        }
        return if (changed) out.toByteArray() else null
    }

    /** Lê as informações de um SPS (NAL completo, com o byte de cabeçalho). */
    fun parse(nal: ByteArray): Info? = runCatching {
        val r = BitReader(unescape(nal, 1, nal.size - 1))
        val st = State()
        parseSps(r, null, st)
        Info(st.width, st.height, st.profile, st.refFrames, st.hadRestriction, st.reorder, st.decBuf)
    }.getOrNull()

    /** NAL SPS completo → NAL SPS reescrito, ou null se não deu para reescrever com segurança. */
    fun fixSpsNal(nal: ByteArray): ByteArray? = runCatching {
        val rbsp = unescape(nal, 1, nal.size - 1)
        val st = State()
        val w = BitWriter()
        parseSps(BitReader(rbsp), w, st)
        if (st.hadRestriction && st.reorder == 0 && st.decBuf <= maxOf(1, st.refFrames)) return null // já está bom
        val fixed = byteArrayOf(nal[0]) + escape(w.toByteArray())
        // verificação: o SPS novo tem de descrever exatamente o mesmo vídeo
        val chk = parse(fixed) ?: return null
        if (chk.width != st.width || chk.height != st.height || chk.profile != st.profile ||
            chk.reorder != 0 || !chk.hadRestriction) return null
        fixed
    }.getOrNull()

    // ------------------------------------------------------------------ parser/escritor
    private class State {
        var width = 0; var height = 0; var profile = 0; var refFrames = 1
        var hadRestriction = false; var reorder = -1; var decBuf = -1
    }

    /**
     * Lê o SPS; se [w] != null copia tudo para [w] e, no VUI, escreve bitstream_restriction com
     * reordenação zero (criando o VUI se não existir).
     */
    /** Só para testes: o mesmo SPS sem VUI (simula codificadores que não escrevem VUI). */
    fun withoutVui(nal: ByteArray): ByteArray? = runCatching {
        val w = BitWriter()
        parseSps(BitReader(unescape(nal, 1, nal.size - 1)), w, State(), strip = true)
        byteArrayOf(nal[0]) + escape(w.toByteArray())
    }.getOrNull()

    private fun parseSps(r: BitReader, w: BitWriter?, st: State, strip: Boolean = false) {
        fun u(n: Int): Int { val v = r.u(n); w?.u(n, v); return v }
        fun ue(): Int { val v = r.ue(); w?.ue(v); return v }
        fun se(): Int { val v = r.se(); w?.se(v); return v }

        val profile = u(8); st.profile = profile
        u(8); u(8)                                  // constraint flags, level
        ue()                                        // seq_parameter_set_id
        var chroma = 1
        if (profile in intArrayOf(100, 110, 122, 244, 44, 83, 86, 118, 128, 138, 139, 134, 135)) {
            chroma = ue()
            if (chroma == 3) u(1)
            ue(); ue(); u(1)                        // bit depths, qpprime
            if (u(1) == 1) throw IllegalStateException("matriz de escala não suportada")
        }
        ue()                                        // log2_max_frame_num_minus4
        when (ue()) {                               // pic_order_cnt_type
            0 -> ue()
            1 -> { u(1); se(); se(); val n = ue(); repeat(n) { se() } }
        }
        val refs = ue(); st.refFrames = refs
        u(1)                                        // gaps_in_frame_num_allowed
        val wMbs = ue() + 1
        val hMap = ue() + 1
        val frameMbsOnly = u(1)
        if (frameMbsOnly == 0) u(1)
        u(1)                                        // direct_8x8_inference
        var cl = 0; var cr = 0; var ct = 0; var cb = 0
        if (u(1) == 1) { cl = ue(); cr = ue(); ct = ue(); cb = ue() }
        val cropX = if (chroma == 0) 1 else 2
        val cropY = (if (chroma == 1) 2 else 1) * (2 - frameMbsOnly)
        st.width = wMbs * 16 - cropX * (cl + cr)
        st.height = (2 - frameMbsOnly) * hMap * 16 - cropY * (ct + cb)

        // ---- VUI
        if (strip) { w?.u(1, 0); w?.trailing(); return }
        val vuiPresent = r.u(1)
        w?.u(1, 1)                                  // sempre escreve um VUI
        if (vuiPresent == 1) {
            if (u(1) == 1) { if (u(8) == 255) { u(16); u(16) } }       // aspect ratio
            if (u(1) == 1) u(1)                                         // overscan
            if (u(1) == 1) { u(3); u(1); if (u(1) == 1) { u(8); u(8); u(8) } } // video signal
            if (u(1) == 1) { ue(); ue() }                               // chroma loc
            if (u(1) == 1) { u(32); u(32); u(1) }                       // timing
            val nal = u(1); if (nal == 1) hrd(::u, ::ue)
            val vcl = u(1); if (vcl == 1) hrd(::u, ::ue)
            if (nal == 1 || vcl == 1) u(1)                              // low_delay_hrd
            u(1)                                                        // pic_struct_present
            val restr = r.u(1)
            if (restr == 1) {
                st.hadRestriction = true
                val mv = r.u(1); val bpp = r.ue(); val bpm = r.ue(); val lh = r.ue(); val lv = r.ue()
                st.reorder = r.ue(); st.decBuf = r.ue()
                w?.let { writeRestriction(it, mv, bpp, bpm, lh, lv, refs) }
            } else w?.let { writeRestriction(it, 1, 2, 1, 16, 16, refs) }
        } else {
            // VUI vazio + restrição
            w?.let {
                it.u(1, 0); it.u(1, 0); it.u(1, 0); it.u(1, 0); it.u(1, 0) // aspect, overscan, signal, chroma, timing
                it.u(1, 0); it.u(1, 0)                                     // nal/vcl hrd
                it.u(1, 0)                                                 // pic_struct
                writeRestriction(it, 1, 2, 1, 16, 16, refs)
            }
        }
        w?.trailing()
    }

    private fun writeRestriction(w: BitWriter, mv: Int, bpp: Int, bpm: Int, lh: Int, lv: Int, refs: Int) {
        w.u(1, 1)                    // bitstream_restriction_flag
        w.u(1, mv); w.ue(bpp); w.ue(bpm); w.ue(lh); w.ue(lv)
        w.ue(0)                      // max_num_reorder_frames = 0 → saída imediata
        w.ue(maxOf(1, refs))         // max_dec_frame_buffering
    }

    private fun hrd(u: (Int) -> Int, ue: () -> Int) {
        val cnt = ue() + 1
        u(4); u(4)
        repeat(cnt) { ue(); ue(); u(1) }
        u(5); u(5); u(5); u(5)
    }

    // ------------------------------------------------------------------ bits
    private class BitReader(private val b: ByteArray) {
        private var pos = 0
        fun u(n: Int): Int {
            var v = 0L
            repeat(n) {
                if (pos >= b.size * 8) throw IllegalStateException("fim do SPS")
                v = (v shl 1) or ((b[pos ushr 3].toInt() ushr (7 - (pos and 7))) and 1).toLong(); pos++
            }
            return v.toInt()
        }
        fun ue(): Int {
            var z = 0
            while (u(1) == 0) { z++; if (z > 31) throw IllegalStateException("ue inválido") }
            return if (z == 0) 0 else ((1L shl z) - 1 + u(z).toLong()).toInt()
        }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
    }

    private class BitWriter {
        private val out = ByteArrayOutputStream()
        private var cur = 0; private var n = 0
        fun bit(b: Int) { cur = (cur shl 1) or (b and 1); n++; if (n == 8) { out.write(cur); cur = 0; n = 0 } }
        fun u(bits: Int, v: Int) { for (i in bits - 1 downTo 0) bit(((v.toLong() ushr i) and 1).toInt()) }
        fun ue(v: Int) {
            val x = v.toLong() + 1
            val len = 64 - java.lang.Long.numberOfLeadingZeros(x)
            repeat(len - 1) { bit(0) }
            for (i in len - 1 downTo 0) bit(((x ushr i) and 1).toInt())
        }
        fun se(v: Int) = ue(if (v > 0) 2 * v - 1 else -2 * v)
        fun trailing() { bit(1); while (n != 0) bit(0) }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    // ------------------------------------------------------------------ NAL helpers
    /** Remove os bytes de prevenção de emulação (00 00 03 → 00 00). */
    private fun unescape(b: ByteArray, off: Int, len: Int): ByteArray {
        val o = ByteArrayOutputStream(len); var zeros = 0
        for (i in off until off + len) {
            val v = b[i].toInt() and 0xFF
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            o.write(v); zeros = if (v == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    /** Insere bytes de prevenção de emulação. */
    private fun escape(b: ByteArray): ByteArray {
        val o = ByteArrayOutputStream(b.size + 8); var zeros = 0
        for (x in b) {
            val v = x.toInt() and 0xFF
            if (zeros >= 2 && v <= 3) { o.write(3); zeros = 0 }
            o.write(v); zeros = if (v == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    /** (início, fim) de cada NAL (sem o start code) num trecho Annex-B. */
    private fun splitAnnexB(b: ByteArray, off: Int, len: Int): List<Pair<Int, Int>> {
        val end = off + len
        val starts = ArrayList<Int>()
        var i = off
        while (i + 3 <= end) {
            if (b[i].toInt() == 0 && b[i + 1].toInt() == 0 && b[i + 2].toInt() == 1) { starts.add(i + 3); i += 3 } else i++
        }
        val res = ArrayList<Pair<Int, Int>>()
        for (k in starts.indices) {
            var e = if (k + 1 < starts.size) starts[k + 1] - 3 else end
            if (k + 1 < starts.size && e > starts[k] && b[e - 1].toInt() == 0) e-- // start code de 4 bytes
            if (e > starts[k]) res.add(starts[k] to e)
        }
        return res
    }
}
