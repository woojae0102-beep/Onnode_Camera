package com.onnode.depthpoc.ar

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.util.Log
import com.google.ar.core.Frame
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Draws ARCore camera feed as a full-screen EXTERNAL_OES textured quad.
 * Structure follows ARCore HelloAR BackgroundRenderer (Kotlin port, minimal).
 */
class BackgroundRenderer {
    private var program = 0
    private var positionAttrib = -1
    private var texCoordAttrib = -1
    private var textureUniform = -1
    private var quadVertices: FloatBuffer? = null
    private var quadTexCoords: FloatBuffer? = null
    private var quadTexCoordsTransformed: FloatBuffer? = null
    private var textureId = -1
    var lastError: String? = null
        private set

    fun createOnGlThread() {
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureId = textures[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

        val vs = """
            attribute vec4 a_Position;
            attribute vec2 a_TexCoord;
            varying vec2 v_TexCoord;
            void main() {
              gl_Position = a_Position;
              v_TexCoord = a_TexCoord;
            }
        """.trimIndent()
        val fs = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 v_TexCoord;
            uniform samplerExternalOES u_Texture;
            void main() {
              gl_FragColor = texture2D(u_Texture, v_TexCoord);
            }
        """.trimIndent()

        val vShader = loadShader(GLES20.GL_VERTEX_SHADER, vs)
        val fShader = loadShader(GLES20.GL_FRAGMENT_SHADER, fs)
        program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vShader)
        GLES20.glAttachShader(program, fShader)
        GLES20.glLinkProgram(program)
        val link = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, link, 0)
        if (link[0] != GLES20.GL_TRUE) {
            lastError = GLES20.glGetProgramInfoLog(program)
            Log.e(TAG, "Program link failed: $lastError")
            program = 0
            return
        }
        positionAttrib = GLES20.glGetAttribLocation(program, "a_Position")
        texCoordAttrib = GLES20.glGetAttribLocation(program, "a_TexCoord")
        textureUniform = GLES20.glGetUniformLocation(program, "u_Texture")

        // Full-screen quad (NDC): triangle strip
        val verts = floatArrayOf(
            -1f, -1f, 0f,
            +1f, -1f, 0f,
            -1f, +1f, 0f,
            +1f, +1f, 0f
        )
        quadVertices = byteBuffer(verts.size * 4).asFloatBuffer().put(verts).also { it.position(0) }

        // Display UV before transform (top-left origin for ARCore transformDisplayUvCoords)
        val uvs = floatArrayOf(
            0f, 1f,
            1f, 1f,
            0f, 0f,
            1f, 0f
        )
        quadTexCoords = byteBuffer(uvs.size * 4).asFloatBuffer().put(uvs).also { it.position(0) }
        quadTexCoordsTransformed = byteBuffer(uvs.size * 4).asFloatBuffer()
        lastError = null
    }

    fun cameraTextureId(): Int = textureId

    fun draw(frame: Frame) {
        if (program == 0 || textureId < 0) return
        val transformed = quadTexCoordsTransformed ?: return
        val src = quadTexCoords ?: return
        val verts = quadVertices ?: return

        // Copy then transform UVs for current display geometry
        transformed.position(0)
        src.position(0)
        transformed.put(src)
        transformed.position(0)
        src.position(0)
        frame.transformDisplayUvCoords(src, transformed)

        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glUseProgram(program)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(textureUniform, 0)

        GLES20.glEnableVertexAttribArray(positionAttrib)
        GLES20.glVertexAttribPointer(positionAttrib, 3, GLES20.GL_FLOAT, false, 0, verts)
        GLES20.glEnableVertexAttribArray(texCoordAttrib)
        GLES20.glVertexAttribPointer(texCoordAttrib, 2, GLES20.GL_FLOAT, false, 0, transformed)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(positionAttrib)
        GLES20.glDisableVertexAttribArray(texCoordAttrib)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        GLES20.glDepthMask(true)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        checkGl("draw")
    }

    private fun loadShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        if (compiled[0] == 0) {
            lastError = GLES20.glGetShaderInfoLog(shader)
            Log.e(TAG, "Shader compile failed: $lastError")
            GLES20.glDeleteShader(shader)
            return 0
        }
        return shader
    }

    private fun checkGl(where: String) {
        val err = GLES20.glGetError()
        if (err != GLES20.GL_NO_ERROR) {
            lastError = "$where glError=0x${Integer.toHexString(err)}"
            Log.e(TAG, lastError!!)
        }
    }

    private fun byteBuffer(bytes: Int): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder())

    companion object {
        private const val TAG = "BackgroundRenderer"
    }
}
