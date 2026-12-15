package dev.codeconjurer.magmapper

import android.opengl.GLES11Ext
import android.opengl.GLES30
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import java.nio.FloatBuffer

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

/** Large camera-facing cloud billboards with a procedural lumpy texture. */
class FogRenderer {
    private var prog = 0
    private var uView = 0
    private var uProj = 0
    private var quadVbo = 0
    private var instVbo = 0
    private lateinit var buf: FloatBuffer

    fun create(max: Int) {
        prog = Gl.program(VS, FS)
        uView = GLES30.glGetUniformLocation(prog, "uView")
        uProj = GLES30.glGetUniformLocation(prog, "uProj")
        val ids = IntArray(2)
        GLES30.glGenBuffers(2, ids, 0)
        quadVbo = ids[0]; instVbo = ids[1]
        val quad = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, quad.size * 4, Gl.floats(quad), GLES30.GL_STATIC_DRAW)
        buf = Gl.floats(max * STRIDE)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, max * STRIDE * 4, null, GLES30.GL_DYNAMIC_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** data per puff: position(3), premultiplied colour(4), half width(1), half height(1), seed(1). */
    fun draw(view: FloatArray, proj: FloatArray, data: FloatArray, count: Int) {
        if (count <= 0) return
        buf.clear()
        buf.put(data, 0, count * STRIDE)
        buf.position(0)
        GLES30.glUseProgram(prog)
        GLES30.glUniformMatrix4fv(uView, 1, false, view, 0)
        GLES30.glUniformMatrix4fv(uProj, 1, false, proj, 0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, quadVbo)
        GLES30.glEnableVertexAttribArray(0)
        GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 8, 0)
        GLES30.glVertexAttribDivisor(0, 0)

        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, instVbo)
        GLES30.glBufferSubData(GLES30.GL_ARRAY_BUFFER, 0, count * STRIDE * 4, buf)
        val bytes = STRIDE * 4
        GLES30.glEnableVertexAttribArray(1); GLES30.glVertexAttribPointer(1, 3, GLES30.GL_FLOAT, false, bytes, 0)
        GLES30.glEnableVertexAttribArray(2); GLES30.glVertexAttribPointer(2, 4, GLES30.GL_FLOAT, false, bytes, 12)
        GLES30.glEnableVertexAttribArray(3); GLES30.glVertexAttribPointer(3, 2, GLES30.GL_FLOAT, false, bytes, 28)
        GLES30.glEnableVertexAttribArray(4); GLES30.glVertexAttribPointer(4, 1, GLES30.GL_FLOAT, false, bytes, 36)
        for (loc in 1..4) GLES30.glVertexAttribDivisor(loc, 1)

        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_ONE, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDrawArraysInstanced(GLES30.GL_TRIANGLE_STRIP, 0, 4, count)
        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glDepthMask(true)
        for (loc in 0..4) { GLES30.glVertexAttribDivisor(loc, 0); GLES30.glDisableVertexAttribArray(loc) }
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    companion object {
        const val STRIDE = 10
        private const val VS = """#version 300 es
layout(location = 0) in vec2 aCorner;
layout(location = 1) in vec3 iPos;
layout(location = 2) in vec4 iCol;
layout(location = 3) in vec2 iHalf;
layout(location = 4) in float iSeed;
uniform mat4 uView;
uniform mat4 uProj;
out vec2 vUV;
out vec4 vCol;
out float vSeed;
void main() {
  vec4 v = uView * vec4(iPos, 1.0);
  v.xy += aCorner * iHalf;
  gl_Position = uProj * v;
  vUV = aCorner;
  vCol = iCol;
  vSeed = iSeed;
}
"""
        private const val FS = """#version 300 es
precision highp float;
in vec2 vUV;
in vec4 vCol;
in float vSeed;
out vec4 o;
float h(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
float n(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  f = f * f * (3.0 - 2.0 * f);
  return mix(mix(h(i), h(i + vec2(1.0, 0.0)), f.x), mix(h(i + vec2(0.0, 1.0)), h(i + vec2(1.0, 1.0)), f.x), f.y);
}
void main() {
  float r2 = dot(vUV, vUV);
  if (r2 > 1.0) discard;
  vec2 q = vUV * 2.0 + vec2(vSeed * 13.7, vSeed * 7.3);
  float cl = 0.55 * n(q) + 0.30 * n(q * 2.1 + 3.1) + 0.15 * n(q * 4.3 + 7.7);
  float a = exp(-r2 * 2.2) * smoothstep(0.2, 0.8, cl + 0.35 * (1.0 - r2));
  o = vCol * a;
}
"""
    }
}
