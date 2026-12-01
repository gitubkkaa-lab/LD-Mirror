package com.ldmirror.app.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.TextView
import com.ldmirror.app.core.LatencyStats
import com.ldmirror.app.core.MirrorState
import com.ldmirror.app.core.Presets

/**
 * Janelinha flutuante com a latência (por cima de qualquer jogo/app; aparece também na TV).
 * Arraste para mudar de lugar. Atualiza 3x por segundo (custo desprezível).
 */
object LatencyOverlay {
    private var view: TextView? = null
    private var lp: WindowManager.LayoutParams? = null
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var app: Context

    fun canShow(ctx: Context) = Settings.canDrawOverlays(ctx)
    fun enabled(ctx: Context) = Presets.prefs(ctx).getBoolean("latency_overlay", false)

    private val tick = object : Runnable {
        override fun run() {
            view?.let { it.text = text(); ui.postDelayed(this, 330) }
        }
    }

    private fun text(): String {
        val s = LatencyStats.snapshot(app)
        if (!MirrorState.running) return "LD Mirror · parado"
        val sb = StringBuilder()
        sb.append("Geral   ").append(s.totalMs?.let { "$it ms" } ?: "calibre").append('\n')
        sb.append("Celular ").append(s.phoneMs).append(" ms")
        if (s.cableMs != null) {
            sb.append("\nCabo    ").append(s.cableMs).append(" ms*")
            sb.append("\nTV      ").append(s.tvMs).append(" ms")
        } else if (s.cableTvMs != null) {
            sb.append("\nCabo+TV ").append(s.cableTvMs).append(" ms*")
        } else {
            sb.append("\nCabo/TV calibre")
        }
        return sb.toString()
    }

    @SuppressLint("ClickableViewAccessibility")
    fun show(ctx: Context) {
        app = ctx.applicationContext
        if (view != null || !canShow(app)) return
        val wm = app.getSystemService(WindowManager::class.java)
        val dp = { v: Float -> TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, app.resources.displayMetrics).toInt() }
        val tv = TextView(app).apply {
            typeface = android.graphics.Typeface.MONOSPACE
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(8f), dp(5f), dp(8f), dp(5f))
            background = GradientDrawable().apply { cornerRadius = dp(8f).toFloat(); setColor(0xB0000000.toInt()) }
        }
        val p = Presets.prefs(app)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = p.getInt("overlay_x", dp(12f)); y = p.getInt("overlay_y", dp(80f))
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        tv.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y }
                MotionEvent.ACTION_MOVE -> {
                    params.x = startX + (e.rawX - downX).toInt(); params.y = startY + (e.rawY - downY).toInt()
                    runCatching { wm.updateViewLayout(tv, params) }
                }
                MotionEvent.ACTION_UP -> p.edit().putInt("overlay_x", params.x).putInt("overlay_y", params.y).apply()
            }
            true
        }
        if (runCatching { wm.addView(tv, params) }.isSuccess) {
            view = tv; lp = params
            ui.post(tick)
        }
    }

    fun hide() {
        val v = view ?: return
        ui.removeCallbacks(tick)
        runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) }
        view = null; lp = null
    }

    /** Mostra/esconde conforme a opção e o estado da transmissão. */
    fun sync(ctx: Context) {
        if (enabled(ctx) && MirrorState.running) show(ctx) else hide()
    }
}
