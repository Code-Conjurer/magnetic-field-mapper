package dev.codeconjurer.magmapper

import android.opengl.GLES30
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.min

object Gl {
    fun floats(a: FloatArray): FloatBuffer =
        floats(a.size).apply { put(a); position(0) }

    fun floats(n: Int): FloatBuffer =
        ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    private fun shader(type: Int, src: String): Int {
        val s = GLES30.glCreateShader(type)
        GLES30.glShaderSource(s, src)
        GLES30.glCompileShader(s)
        val ok = IntArray(1)
        GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetShaderInfoLog(s)
            GLES30.glDeleteShader(s)
            throw RuntimeException("Shader compile failed: $log")
        }
        return s
    }

    fun program(vs: String, fs: String): Int {
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs))
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) throw RuntimeException("Program link failed: " + GLES30.glGetProgramInfoLog(p))
        return p
    }
}

/** Blue → teal → yellow → red, the same scale as the web prototype. */
object Palette {
    private val S = arrayOf(
        intArrayOf(0x3b, 0x4f, 0xd8),
        intArrayOf(0x4f, 0xc1, 0xc6),
        intArrayOf(0xf7, 0xe4, 0x63),
        intArrayOf(0xe8, 0x45, 0x2c),
    )
    val STOPS_ARGB = intArrayOf(
        0xFF3B4FD8.toInt(), 0xFF4FC1C6.toInt(), 0xFFF7E463.toInt(), 0xFFE8452C.toInt()
    )

    fun write(t0: Float, out: FloatArray, o: Int) {
        val t = (if (t0.isNaN()) 0f else t0).coerceIn(0f, 1f) * 3f
        val i = min(2, t.toInt())
        val f = t - i
        val a = S[i]
        val b = S[i + 1]
        for (k in 0..2) out[o + k] = (a[k] + (b[k] - a[k]) * f) / 255f
    }
}
