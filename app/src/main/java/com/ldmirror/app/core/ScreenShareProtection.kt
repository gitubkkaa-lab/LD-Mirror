package com.ldmirror.app.core

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings

/**
 * Android 15+: durante o compartilhamento da tela inteira, o sistema esconde as notificações
 * (proteção de compartilhamento de tela). O interruptor oficial fica em
 * Opções do desenvolvedor → "Desativar proteções de compartilhamento de tela".
 * Com a permissão WRITE_SECURE_SETTINGS (concedida uma vez via ADB) o app liga isso sozinho
 * enquanto espelha e devolve como estava ao parar.
 */
object ScreenShareProtection {
    private const val KEY = "disable_screen_share_protections_for_apps_and_notifications"
    const val ADB_COMMAND = "adb shell pm grant com.ldmirror.app android.permission.WRITE_SECURE_SETTINGS"
    private var previous: Int? = null

    /** true se este Android esconde notificações ao compartilhar a tela. */
    fun applies() = Build.VERSION.SDK_INT >= 35

    /** true se as notificações vão ficar escondidas durante o espelhamento. */
    fun hidesNotifications(ctx: Context): Boolean =
        applies() && runCatching { Settings.Global.getInt(ctx.contentResolver, KEY, 0) == 0 }.getOrDefault(true)

    fun canToggle(ctx: Context) =
        ctx.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    /** O celular tem root (binário su)? */
    fun hasRoot(): Boolean = listOf("/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
        "/debug_ramdisk/su", "/system_ext/bin/su", "/data/adb/ksu/bin/su", "/data/adb/magisk/su")
        .any { runCatching { java.io.File(it).exists() }.getOrDefault(false) } ||
        runCatching { Runtime.getRuntime().exec(arrayOf("which", "su")).inputStream.bufferedReader().readLine() != null }.getOrDefault(false)

    /**
     * Pede o superusuário (Magisk/KernelSU/APatch) e concede a permissão a si mesmo.
     * Não depende de achar o "su" antes: o Magisk esconde o binário de apps comuns, então
     * simplesmente executa "su" (é isso que faz o Magisk mostrar o pedido de acesso).
     * Os comandos vão pela entrada padrão, o jeito mais compatível com todos os gerenciadores.
     * Roda fora da thread principal. Retorna true se deu certo.
     */
    /** Última resposta do root, para mostrar na tela (por que não funcionou). */
    @Volatile var lastRootResult = ""

    fun grantWithRoot(ctx: Context): Boolean {
        val log = StringBuilder()
        val cmd = "pm grant ${ctx.packageName} android.permission.WRITE_SECURE_SETTINGS"
        for (su in listOf("su", "/system/bin/su", "/system/xbin/su", "/sbin/su", "/debug_ramdisk/su", "/data/adb/ksu/bin/su")) {
            val ok = runCatching {
                val p = ProcessBuilder(su).redirectErrorStream(true).start()
                p.outputStream.bufferedWriter().use { w -> w.write("$cmd\nexit\n"); w.flush() }
                val finished = p.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) // tempo para tocar em "Permitir"
                val out = runCatching { p.inputStream.bufferedReader().readText().trim() }.getOrDefault("")
                val line = if (!finished) { p.destroy(); "$su: sem resposta em 60 s" }
                    else "$su: código ${p.exitValue()} ${out.take(120)}"
                log.append(line).append('\n'); AppLog.i("Root $line")
                finished && canToggle(ctx)
            }.getOrElse { e ->
                val line = "$su: ${if (e is java.io.IOException) "não encontrado" else e.javaClass.simpleName} (${e.message?.take(80)})"
                log.append(line).append('\n'); AppLog.i("Root $line"); false
            }
            if (ok || canToggle(ctx)) { lastRootResult = "OK"; return true }
            // "su" existe e respondeu (negado): não adianta tentar os outros caminhos
            if (log.contains("código")) break
        }
        lastRootResult = log.toString().trim()
        return false
    }

    /** Ao iniciar: mostra as notificações normalmente (se o usuário permitiu e a opção estiver ligada). */
    fun relax(ctx: Context) {
        if (!applies() || !canToggle(ctx)) return
        if (!Presets.prefs(ctx).getBoolean("show_notifications", true)) return
        runCatching {
            val cur = Settings.Global.getInt(ctx.contentResolver, KEY, 0)
            if (cur == 0) {
                previous = cur
                Settings.Global.putInt(ctx.contentResolver, KEY, 1)
                AppLog.i("Notificações visíveis durante o espelhamento (proteção desativada temporariamente)")
            }
        }
    }

    /** Ao parar: devolve a proteção como estava. */
    fun restore(ctx: Context) {
        val p = previous ?: return
        previous = null
        runCatching { Settings.Global.putInt(ctx.contentResolver, KEY, p) }
    }
}
