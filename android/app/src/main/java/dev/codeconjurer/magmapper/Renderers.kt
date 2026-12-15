package dev.codeconjurer.magmapper

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Draws the ARCore camera image behind everything. */
class BackgroundRenderer {
    var textureId = 0
        private set
    private var prog = 0
    private var aPos = 0
    private var aTex = 0
    private var uTex = 0
    private val quad: FloatBuffer = Gl.floats(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    private val uv: FloatBuffer = Gl.floats(8)

    fun create() {
        val t = IntArray(1)
        GLES30.glGenTextures(1, t, 0)
        textureId = t[0]
        val target = GLES11Ext.GL_TEXTURE_EXTERNAL_OES
        GLES30.glBindTexture(target, textureId)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(target, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        prog = Gl.program(VS, FS)
        aPos = GLES30.glGetAttribLocation(prog, "a_Position")
        aTex = GLES30.glGetAttribLocation(prog, "a_TexCoord")
        uTex = GLES30.glGetUniformLocation(prog, "sTexture")
    }

    fun draw(frame: Frame) {
        if (frame.hasDisplayGeometryChanged()) {
            quad.position(0); uv.position(0)
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                Coordinates2d.TEXTURE_NORMALIZED, uv
            )
        }
        if (frame.timestamp == 0L) return
        quad.position(0); uv.position(0)
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES30.glUseProgram(prog)
        GLES30.glUniform1i(uTex, 0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aTex, 2, GLES30.GL_FLOAT, false, 0, uv)
        GLES30.glEnableVertexAttribArray(aTex)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPos)
        GLES30.glDisableVertexAttribArray(aTex)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private companion object {
        const val VS = """
attribute vec4 a_Position;
attribute vec2 a_TexCoord;
varying vec2 v_TexCoord;
void main() { gl_Position = a_Position; v_TexCoord = a_TexCoord; }
"""
        const val FS = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 v_TexCoord;
uniform samplerExternalOES sTexture;
void main() { gl_FragColor = texture2D(sTexture, v_TexCoord); }
"""
    }
}

/** Instanced cone "needles": one per grid cell, plus single extra arrows. */
class ArrowRenderer {
    private var prog = 0
    private var uVP = 0
    private var uSize = 0
    private var meshVbo = 0
    private var instVbo = 0
    private var oneVbo = 0
    private var vertCount = 0
    private lateinit var instBuf: FloatBuffer
    private val one: FloatBuffer = Gl.floats(9)

    fun create(max: Int) {
        prog = Gl.program(VS, FS)
        uVP = GLES30.glGetUniformLocation(prog, "uVP")
        uSize = GLES30.glGetUniformLocation(prog, "uSize")
        val mesh = cone(10)
        vertCount = mesh.size / 6
        val ids = IntArray(3)
        GLES30.glGenBuffers(3, ids, 0)
        meshVbo = ids[0]; instVbo = ids[1]; oneVbo = ids[2]
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, meshVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, mesh.size * 4, Gl.floats(mesh), GLES30.GL_STATIC_DRAW)
        instBuf = Gl.floats(max * 9)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, max * 9 * 4, null, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, oneVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, 9 * 4, null, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    fun upload(data: FloatArray, count: Int) {
        if (count <= 0) return
        instBuf.clear()
        instBuf.put(data, 0, count * 9)
        instBuf.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, count * 9 * 4, instBuf)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    fun drawMap(vp: FloatArray, count: Int, width: Float, length: Float) =
        drawWith(instVbo, count, vp, width, length)

    fun drawOne(vp: FloatArray, pos: FloatArray, dir: FloatArray, col: FloatArray, width: Float, length: Float) {
        one.clear()
        one.put(pos, 0, 3).put(dir, 0, 3).put(col, 0, 3)
        one.position(0)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, oneVbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, 9 * 4, one)
        drawWith(oneVbo, 1, vp, width, length)
    }

    private fun drawWith(vbo: Int, count: Int, vp: FloatArray, width: Float, length: Float) {
        if (count <= 0) return
        GLES30.glUseProgram(prog)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glUniformMatrix4fv(uVP, 1, false, vp, 0)
        GLES30.glUniform2f(uSize, width, length)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, meshVbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 3, GLES30.GL_FLOAT, false, 24, 0)
        GLES30.glVertexAttribDivisor(0, 0)
        GLES30.glEnableVertexAttribArray(1)
        GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, 24, 12)
        GLES30.glVertexAttribDivisor(1, 0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, vbo)
        for (k in 0..2) {
            val loc = 2 + k
            GLES30.glEnableVertexAttribArray(loc)
            GLES30.glVertexAttribPointer(loc, 3, GLES30.GL_FLOAT, false, 36, k * 12)
            GLES30.glVertexAttribDivisor(loc, 1)
        }
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLES, 0, vertCount, count)
        for (loc in 0..4) {
            GLES30.glVertexAttribDivisor(loc, 0)
            GLES30.glDisableVertexAttribArray(loc)
        }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** Unit cone along +Y, centred on the origin: position(3) + normal(3) per vertex. */
    private fun cone(seg: Int): FloatArray {
        val out = ArrayList<Float>()
        fun v(x: Float, y: Float, z: Float, n: FloatArray) {
            out.add(x); out.add(y); out.add(z); out.add(n[0]); out.add(n[1]); out.add(n[2])
        }
        fun side(a: Double): FloatArray {
            val x = cos(a).toFloat(); val z = sin(a).toFloat()
            val l = sqrt(x * x + 0.25f + z * z)
            return floatArrayOf(x / l, 0.5f / l, z / l)
        }
        val down = floatArrayOf(0f, -1f, 0f)
        for (i in 0 until seg) {
            val a0 = 2 * PI * i / seg
            val a1 = 2 * PI * (i + 1) / seg
            val x0 = 0.5f * cos(a0).toFloat(); val z0 = 0.5f * sin(a0).toFloat()
            val x1 = 0.5f * cos(a1).toFloat(); val z1 = 0.5f * sin(a1).toFloat()
            v(x0, -0.5f, z0, side(a0))
            v(x1, -0.5f, z1, side(a1))
            v(0f, 0.5f, 0f, side((a0 + a1) / 2))
            v(0f, -0.5f, 0f, down)
            v(x1, -0.5f, z1, down)
            v(x0, -0.5f, z0, down)
        }
        return out.toFloatArray()
    }

    private companion object {
        const val VS = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNrm;
layout(location = 2) in vec3 iPos;
layout(location = 3) in vec3 iDir;
layout(location = 4) in vec3 iCol;
uniform mat4 uVP;
uniform vec2 uSize;
out vec3 vCol;
void main() {
  vec3 d = normalize(iDir);
  vec3 h = abs(d.y) < 0.99 ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0);
  vec3 x = normalize(cross(h, d));
  vec3 z = cross(x, d);
  vec3 p = iPos + x * aPos.x * uSize.x + d * aPos.y * uSize.y + z * aPos.z * uSize.x;
  vec3 n = normalize(x * aNrm.x + d * aNrm.y + z * aNrm.z);
  float l = 0.55 + 0.45 * max(dot(n, normalize(vec3(0.4, 1.0, 0.3))), 0.0);
  vCol = iCol * l;
  gl_Position = uVP * vec4(p, 1.0);
}
"""
        const val FS = """#version 300 es
precision mediump float;
in vec3 vCol;
out vec4 o;
void main() { o = vec4(vCol, 1.0); }
"""
    }
}
