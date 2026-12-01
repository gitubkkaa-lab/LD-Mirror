package com.ldmirror.app.core

/**
 * Mantém a conexão com o cabo LD39/LD29 aberta depois de "Parar", como o app original.
 * O cabo não percebe o fim da sessão: se a conexão fechar, ele fica preso esperando e só
 * volta tirando o cabo. Mantendo a conexão (e respondendo aos batimentos), o próximo
 * "Iniciar" reaproveita tudo e o vídeo começa na hora.
 */
object CableSession {
    @Volatile private var parked: OneBitLink? = null
    @Volatile var deviceName = ""
        private set

    fun park(link: OneBitLink, devName: String) {
        parked?.takeIf { it !== link }?.close()
        link.onRestartRequested = null
        link.onLost = { reason ->
            AppLog.i("Conexão guardada com o cabo encerrada: $reason")
            drop()
        }
        parked = link
        deviceName = devName
        AppLog.i("Cabo mantido conectado em segundo plano (o próximo Iniciar é imediato)")
    }

    /** Devolve a conexão guardada, se ainda estiver viva. */
    fun take(): OneBitLink? {
        val l = parked ?: return null
        parked = null
        return if (l.isAlive) l else { l.close(); null }
    }

    fun drop() {
        parked?.close()
        parked = null
    }
}
