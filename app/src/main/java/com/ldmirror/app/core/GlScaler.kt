package com.ldmirror.app.core

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Tela cheia sem cortes: recebe a tela na proporção do celular (ex.: 20:9) e a ESTICA na GPU
 * para o vídeo 16:9 do codificador. Assim o cabo recebe um 16:9 normal e não precisa do modo
 * "tela cheia" dele (que corta as laterais). Custo: 1 desenho de GPU por quadro (~1 ms).
 * Mantém o horário de captura de cada quadro (latência e ritmo continuam corretos).
 */
class GlScaler(private val outSurface: Surface, private val inW: Int, private val inH: Int, looper: Looper) {
    private val handler = Handler(looper)
    lateinit var inputSurface: Surface
        private set

    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var tex = 0
    private var program = 0
    private var aPos = 0; private var aTex = 0; private var uTexM = 0
    private var outW = 0; private var outH = 0
    private lateinit var st: SurfaceTexture
    private val mtx = FloatArray(16)
    @Volatile private var released = false

    private val quad: FloatBuffer = floats(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val uv: FloatBuffer = floats(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

    /** Cria tudo na thread de GPU; lança exceção se o celular não suportar (o app volta ao modo normal). */
    fun start() {
        var err: Throwable? = null
        val done = CountDownLatch(1)
        handler.post {
            try { setup() } catch (t: Throwable) { err = t }
            done.countDown()
        }
        if (!done.await(2, TimeUnit.SECONDS)) throw IllegalStateException("GPU não respondeu")
        err?.let { release(); throw it }
    }

    private fun setup() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val ver = IntArray(2)
        check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
        val attribs = intArrayOf(
            EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
            EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
            0x3142, 1,                      // EGL_RECORDABLE_ANDROID: superfície de codificador
            EGL14.EGL_NONE)
        val configs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
        check(EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "eglChooseConfig" }
        context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0], outSurface, intArrayOf(EGL14.EGL_NONE), 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent" }
        val wh = IntArray(1)
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_WIDTH, wh, 0); outW = wh[0]
        EGL14.eglQuerySurface(display, eglSurface, EGL14.EGL_HEIGHT, wh, 0); outH = wh[0]

        program = link(VS, FS)
        aPos = GLES20.glGetAttribLocation(program, "aPos")
        aTex = GLES20.glGetAttribLocation(program, "aTex")
        uTexM = GLES20.glGetUniformLocation(program, "uTexM")

        val t = IntArray(1); GLES20.glGenTextures(1, t, 0); tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

        st = SurfaceTexture(tex)
        st.setDefaultBufferSize(inW, inH)
        st.setOnFrameAvailableListener({ draw() }, handler)
        inputSurface = Surface(st)
        AppLog.i("Tela cheia pela GPU: ${inW}x$inH → ${outW}x$outH")
    }

    private fun draw() {
        if (released) return
        try {
            st.updateTexImage()
            st.getTransformMatrix(mtx)
            GLES20.glViewport(0, 0, outW, outH)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, quad)
            GLES20.glEnableVertexAttribArray(aTex)
            GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, uv)
            GLES20.glUniformMatrix4fv(uTexM, 1, false, mtx, 0)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            // mesmo horário de captura do quadro original → latência/ritmo continuam corretos
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, st.timestamp)
            EGL14.eglSwapBuffers(display, eglSurface)
        } catch (t: Throwable) {
            AppLog.i("GPU: erro ao desenhar quadro: $t")
        }
    }

    /** Libera tudo (espera terminar, para o codificador poder ser liberado depois com segurança). */
    fun release() {
        if (released) return
        released = true
        val done = CountDownLatch(1)
        handler.post {
            runCatching { if (::st.isInitialized) { st.setOnFrameAvailableListener(null); st.release() } }
            runCatching { if (::inputSurface.isInitialized) inputSurface.release() }
            runCatching {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                    if (eglSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, eglSurface)
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
                    EGL14.eglTerminate(display)
                }
            }
            done.countDown()
        }
        done.await(1, TimeUnit.SECONDS)
    }

    private fun link(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: " + GLES20.glGetShaderInfoLog(s) }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, compile(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, compile(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        private val VS = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uTexM;
            varying vec2 v;
            void main() { gl_Position = aPos; v = (uTexM * aTex).xy; }
        """.trimIndent()
        private val FS = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v;
            uniform samplerExternalOES s;
            void main() { gl_FragColor = texture2D(s, v); }
        """.trimIndent()
        private fun floats(vararg f: Float): FloatBuffer =
            ByteBuffer.allocateDirect(f.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(f); position(0) }
    }
}
