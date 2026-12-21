package com.acuityframe.app.depth

import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.os.SystemClock
import android.util.Log
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.NotYetAvailableException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/** Draws ARCore's unmodified camera texture and measures depth at the reticle. */
internal class DepthRenderer(
    private val sessionSource: () -> Session?,
    private val displayRotation: () -> Int,
    private val onReading: (Int?) -> Unit,
    private val onError: () -> Unit,
) : GLSurfaceView.Renderer {
    private val quad = floatBuffer(8).apply {
        put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
        rewind()
    }
    private val textureCoords = floatBuffer(8)
    private val center = floatArrayOf(0f, 0f)
    private val depthCoords = FloatArray(2)
    private var width = 0
    private var height = 0
    private var rotation = -1
    private var texture = 0
    private var program = 0
    private var positionAttribute = -1
    private var uvAttribute = -1
    private var boundSession: Session? = null
    private var lastReadingAt = -200L
    private var geometryDirty = true

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        boundSession = null
        geometryDirty = true
        program = 0
        glClearColor(0f, 0f, 0f, 1f)
        try {
            val names = IntArray(1)
            glGenTextures(1, names, 0)
            texture = names[0]
            glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
            glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
            program = createProgram()
            positionAttribute = glGetAttribLocation(program, "position")
            uvAttribute = glGetAttribLocation(program, "uv")
            glUseProgram(program)
            glUniform1i(glGetUniformLocation(program, "cameraTexture"), 0)
        } catch (error: IllegalStateException) {
            Log.w(TAG, "Could not initialize camera texture", error)
            onError()
        }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        glViewport(0, 0, width, height)
        this.width = width
        this.height = height
        geometryDirty = true
    }

    override fun onDrawFrame(gl: GL10?) {
        glClear(GL_COLOR_BUFFER_BIT)
        val session = sessionSource() ?: return
        if (width == 0 || height == 0 || program == 0) return
        if (boundSession !== session) {
            session.setCameraTextureName(texture)
            boundSession = session
            geometryDirty = true
        }
        val displayRotation = displayRotation()
        if (displayRotation != rotation) geometryDirty = true
        if (geometryDirty) {
            session.setDisplayGeometry(displayRotation, width, height)
            rotation = displayRotation
        }

        val frame = try {
            session.update()
        } catch (error: CameraNotAvailableException) {
            Log.w(TAG, "Depth camera unavailable", error)
            onError()
            return
        }
        if (frame.timestamp == 0L) return

        if (geometryDirty || frame.hasDisplayGeometryChanged()) {
            quad.rewind()
            textureCoords.rewind()
            frame.transformCoordinates2d(
                Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad,
                Coordinates2d.TEXTURE_NORMALIZED, textureCoords,
            )
            geometryDirty = false
        }
        drawCamera()

        val now = SystemClock.elapsedRealtime()
        if (now - lastReadingAt >= 200) {
            lastReadingAt = now
            onReading(if (frame.camera.trackingState == TrackingState.TRACKING) measure(frame) else null)
        }
    }

    private fun drawCamera() {
        glUseProgram(program)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        quad.rewind()
        textureCoords.rewind()
        glVertexAttribPointer(positionAttribute, 2, GL_FLOAT, false, 0, quad)
        glVertexAttribPointer(uvAttribute, 2, GL_FLOAT, false, 0, textureCoords)
        glEnableVertexAttribArray(positionAttribute)
        glEnableVertexAttribArray(uvAttribute)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun measure(frame: Frame): Int? = try {
        frame.transformCoordinates2d(
            Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, center,
            Coordinates2d.TEXTURE_NORMALIZED, depthCoords,
        )
        frame.acquireDepthImage16Bits().use { image ->
            val plane = image.planes[0]
            medianDepthMillimeters(
                plane.buffer, image.width, image.height, plane.rowStride, plane.pixelStride,
                depthCoords[0], depthCoords[1],
            )
        }
    } catch (_: NotYetAvailableException) {
        null
    }

    private fun createProgram(): Int {
        val vertex = compileShader(GL_VERTEX_SHADER, """
            attribute vec2 position;
            attribute vec2 uv;
            varying vec2 cameraUv;
            void main() {
                cameraUv = uv;
                gl_Position = vec4(position, 0.0, 1.0);
            }
        """.trimIndent())
        val fragment = compileShader(GL_FRAGMENT_SHADER, """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 cameraUv;
            uniform samplerExternalOES cameraTexture;
            void main() {
                gl_FragColor = texture2D(cameraTexture, cameraUv);
            }
        """.trimIndent())
        val program = glCreateProgram()
        glAttachShader(program, vertex)
        glAttachShader(program, fragment)
        glLinkProgram(program)
        glDeleteShader(vertex)
        glDeleteShader(fragment)
        val status = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, status, 0)
        check(status[0] == GL_TRUE) { glGetProgramInfoLog(program) }
        return program
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = glCreateShader(type)
        glShaderSource(shader, source)
        glCompileShader(shader)
        val status = IntArray(1)
        glGetShaderiv(shader, GL_COMPILE_STATUS, status, 0)
        check(status[0] == GL_TRUE) { glGetShaderInfoLog(shader) }
        return shader
    }

    private companion object {
        const val TAG = "AcuityDepth"
        fun floatBuffer(size: Int): FloatBuffer =
            ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
    }
}
