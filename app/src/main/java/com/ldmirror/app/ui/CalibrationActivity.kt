package com.ldmirror.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Choreographer
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import com.ldmirror.app.R
import com.ldmirror.app.core.AppLog
import com.ldmirror.app.core.LatencyStats
import com.ldmirror.app.core.MirrorState

/**
 * Calibração do atraso total com a câmera traseira apontada para a TV.
 * A tela pisca preto/branco (o espelhamento leva isso para a TV); a câmera mede quando o
 * brilho da TV muda. Atraso total = (câmera viu a mudança) − (a tela do celular mudou).
 * 12 medidas, usa a mediana.
 */
class CalibrationActivity : Activity() {
    private lateinit var root: View
    private lateinit var info: TextView
    private lateinit var startBtn: Button

    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var tsIsRealtime = true

    @Volatile private var running = false
    @Volatile private var white = false
    @Volatile private var toggleNs = 0L          // quando a tela do celular mudou (relógio monotônico)
    @Volatile private var waitingEdge = false
    private val samples = ArrayList<Int>()
    private var refreshNs = 16_666_666L

    // brilho visto pela câmera (janela deslizante para achar o meio entre claro e escuro)
    private val lumaHist = FloatArray(90)
    private var lumaN = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_calibration)
        root = findViewById(R.id.cal_root)
        info = findViewById(R.id.cal_info)
        startBtn = findViewById(R.id.cal_start)
        @Suppress("DEPRECATION")
        refreshNs = (1_000_000_000L / (windowManager.defaultDisplay.refreshRate.takeIf { it > 1 } ?: 60f)).toLong()
        info.text = getString(if (MirrorState.running) R.string.cal_intro else R.string.cal_need_mirror)
        startBtn.isEnabled = MirrorState.running
        startBtn.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            else begin()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) begin()
        else info.text = getString(R.string.cal_no_camera)
    }

    override fun onPause() {
        super.onPause()
        stop()
    }

    private fun begin() {
        samples.clear(); lumaN = 0
        startBtn.visibility = View.GONE
        info.text = getString(R.string.cal_running, 0, 12)
        running = true
        openCamera()
        Choreographer.getInstance().postFrameCallback(frameCb)
    }

    // ---------------------------------------------------------------- piscar a tela
    private var lastToggleFrame = 0L
    private val frameCb = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!running) return
            if (frameTimeNanos - lastToggleFrame > 700_000_000L && lumaN > 20) {
                lastToggleFrame = frameTimeNanos
                white = !white
                root.setBackgroundColor(if (white) 0xFFFFFFFF.toInt() else 0xFF000000.toInt())
                info.setTextColor(if (white) 0xFF000000.toInt() else 0xFFFFFFFF.toInt())
                // o que é desenhado neste quadro aparece na tela no próximo vsync
                toggleNs = frameTimeNanos + refreshNs
                waitingEdge = true
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    // ---------------------------------------------------------------- câmera
    @SuppressLint("MissingPermission")
    private fun openCamera() {
        val cm = getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull {
            cm.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cm.cameraIdList.firstOrNull() ?: run { info.text = getString(R.string.cal_no_camera); return }
        val ch = cm.getCameraCharacteristics(id)
        tsIsRealtime = ch.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        val fpsRange = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxByOrNull { it.lower * 1000 + it.upper } ?: Range(30, 30)
        val size = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(ImageFormat.YUV_420_888)?.filter { it.width >= 320 }?.minByOrNull { it.width * it.height }
        val w = size?.width ?: 640; val h = size?.height ?: 480

        camThread = HandlerThread("cal-cam").also { it.start() }
        camHandler = Handler(camThread!!.looper)
        reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3).apply {
            setOnImageAvailableListener({ r ->
                val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val plane = img.planes[0]
                    val buf = plane.buffer; val rs = plane.rowStride
                    var sum = 0L; var n = 0
                    // média do brilho na metade central (onde a TV deve estar), amostrando a cada 4 px
                    var y = img.height / 4
                    while (y < img.height * 3 / 4) {
                        var x = img.width / 4
                        while (x < img.width * 3 / 4) { sum += buf.get(y * rs + x).toInt() and 0xFF; n++; x += 4 }
                        y += 4
                    }
                    onLuma(img.timestamp, if (n > 0) sum.toFloat() / n else 0f)
                } finally { img.close() }
            }, camHandler)
        }
        cm.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(cd: CameraDevice) {
                device = cd
                @Suppress("DEPRECATION")
                cd.createCaptureSession(listOf(reader!!.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        val req = cd.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(reader!!.surface)
                            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
                        }
                        s.setRepeatingRequest(req.build(), null, camHandler)
                        // depois de 1,5 s trava a exposição (a TV piscando não pode "enganar" o automático)
                        camHandler?.postDelayed({
                            runCatching {
                                req.set(CaptureRequest.CONTROL_AE_LOCK, true)
                                s.setRepeatingRequest(req.build(), null, camHandler)
                            }
                        }, 1500)
                    }
                    override fun onConfigureFailed(s: CameraCaptureSession) { runOnUiThread { info.text = getString(R.string.cal_no_camera) } }
                }, camHandler)
            }
            override fun onDisconnected(cd: CameraDevice) { cd.close() }
            override fun onError(cd: CameraDevice, error: Int) { cd.close(); runOnUiThread { info.text = getString(R.string.cal_no_camera) } }
        }, camHandler)
    }

    /** Recebe o brilho de cada quadro da câmera; detecta quando a TV trocou de claro/escuro. */
    private fun onLuma(tsRaw: Long, luma: Float) {
        // converte o horário da câmera para o relógio monotônico (o mesmo do Choreographer)
        val ts = if (tsIsRealtime) tsRaw - (SystemClock.elapsedRealtimeNanos() - System.nanoTime()) else tsRaw
        lumaHist[lumaN % lumaHist.size] = luma; lumaN++
        val n = minOf(lumaN, lumaHist.size)
        var mn = 255f; var mx = 0f
        for (i in 0 until n) { mn = minOf(mn, lumaHist[i]); mx = maxOf(mx, lumaHist[i]) }
        if (!waitingEdge || mx - mn < 18f) {
            if (lumaN > 60 && mx - mn < 18f) runOnUiThread { info.text = getString(R.string.cal_aim) }
            return
        }
        val mid = (mn + mx) / 2
        val reached = if (white) luma > mid else luma < mid
        if (reached && ts > toggleNs) {
            waitingEdge = false
            val ms = ((ts - toggleNs) / 1_000_000L).toInt()
            if (ms in 5..800) {
                samples.add(ms)
                val count = samples.size
                runOnUiThread { info.text = getString(R.string.cal_running, count, 12) }
                if (count >= 12) runOnUiThread { finish(samples.sorted()[count / 2]) }
            }
        }
    }

    private fun finish(totalMs: Int) {
        val phone = LatencyStats.phoneMs()
        LatencyStats.saveCalibration(this, totalMs, phone)
        stop()
        root.setBackgroundColor(0xFF101418.toInt()); info.setTextColor(0xFFFFFFFF.toInt())
        val tv = LatencyStats.tvMs(this)
        val rest = (totalMs - phone).coerceAtLeast(0)
        info.text = getString(R.string.cal_done, totalMs, phone,
            if (tv != null) getString(R.string.cal_split, (rest - tv).coerceAtLeast(0), tv) else getString(R.string.cal_joined, rest))
        AppLog.i("Calibração: total $totalMs ms (celular $phone ms, cabo+TV $rest ms) — amostras ${samples.sorted()}")
        startBtn.visibility = View.VISIBLE; startBtn.text = getString(R.string.cal_again)
    }

    private fun stop() {
        running = false
        Choreographer.getInstance().removeFrameCallback(frameCb)
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { reader?.close() }; reader = null
        camThread?.quitSafely(); camThread = null
    }
}
