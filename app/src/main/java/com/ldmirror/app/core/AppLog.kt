package com.ldmirror.app.core

import android.util.Log
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/** Log em memória com tamanho fixo (sem crescimento de RAM). */
object AppLog {
    private const val MAX = 200
    private val lines = ArrayDeque<String>(MAX)
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    @Synchronized
    fun i(msg: String) {
        Log.i("LDMirror", msg)
        if (lines.size >= MAX) lines.pollFirst()
        lines.addLast("${fmt.format(Date())}  $msg")
    }

    @Synchronized fun dump(): String = lines.joinToString("\n")
    @Synchronized fun trim() { while (lines.size > 40) lines.pollFirst() }
    @Synchronized fun clear() = lines.clear()
}
