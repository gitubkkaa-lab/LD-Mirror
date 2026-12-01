package com.ldmirror.app.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.ldmirror.app.core.MirrorState

/**
 * Recebe "cabo conectado" sem mostrar nada. Ao marcar "Usar sempre", o Android passa a
 * dar a permissão USB automaticamente — inclusive quando o cabo reinicia no meio do jogo,
 * sem tirar você do jogo (o espelhamento em andamento reconecta sozinho).
 */
class UsbAttachActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!MirrorState.running && !MirrorState.starting) {
            startActivity(Intent(intent).setClass(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
        finish()
    }
}
