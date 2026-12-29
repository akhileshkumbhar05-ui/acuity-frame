package com.acuityframe.app.camera

import android.graphics.SurfaceTexture
import android.opengl.EGL14.*
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES
import android.opengl.GLES20.*
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import androidx.camera.core.CameraEffect
import androidx.camera.core.SurfaceOutput
import androidx.camera.core.SurfaceProcessor
import androidx.camera.core.SurfaceRequest
import com.acuityframe.app.burst.Plane
import com.acuityframe.app.detail.PhotoOrientation
import com.acuityframe.app.detail.PhotoPoint
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor

/** Lets CameraX draw the viewfinder, and with [video] also the recording, through [view]. */
internal class SteadyEffect(view: SteadyView, video: Boolean, onError: (Throwable) -> Unit) :
    CameraEffect(if (video) PREVIEW or VIDEO_CAPTURE else PREVIEW, view.executor, view, { onError(it) })

/**
 * Enlarges the camera's picture by [crop] and uses the border this hides to cancel hand shake.
 * [onError] is called on a background thread when this phone cannot draw it.
 */
internal class SteadyView(private val onError: (Throwable) -> Unit) : SurfaceProcessor {
    /** How much the picture is enlarged. Without a border there is nothing to steady with. */
    @Volatile var crop = 1f

    /** How the picture has to be turned to look like the screen. CameraX does this later when it also records. */
    @Volatile var orientation = PhotoOrientation.NORMAL

    /** What to hold still, as a share of the screen. */
    @Volatile var anchor = PhotoPoint(0.5f, 0.5f)

    /** The current correction as a share of the picture. The vertical one points up, as in OpenGL. */
    @Volatile private var shift = 0f to 0f

    private val thread = HandlerThread("steady-view").apply { start() }
    private val handler = Handler(thread.looper)
    val executor = Executor { handler.post(it) }

    // Everything below is used only on that thread.
    private var display: EGLDisplay = EGL_NO_DISPLAY
    private var context: EGLContext = EGL_NO_CONTEXT
    private var config: EGLConfig? = null
    private var idle: EGLSurface = EGL_NO_SURFACE
    private var picture = 0
    private var small = 0
    private var smallTexture = 0
    private var frameBuffer = 0
    private var input: SurfaceTexture? = null
    private val outputs = LinkedHashMap<SurfaceOutput, EGLSurface>()
    private val slip = SlipMeter()
    private var steadier = Steadier()
    private var lastTime = 0L
    private var failed = false
    private var missed = 0
    private val fromCamera = FloatArray(16)
    private val toOutput = FloatArray(16)

    /** Where a point on the screen would be if the picture were neither enlarged nor moved. */
    fun inPicture(point: PhotoPoint) = orientation.inverse.rawPoint(source(orientation.rawPoint(point)))

    /** Which point of the camera's picture is drawn at [point], both as shares of its size. */
    private fun source(point: PhotoPoint): PhotoPoint {
        val (x, y) = shift
        return PhotoPoint(
            (0.5f + (point.x - 0.5f) / crop + x).coerceIn(0f, 1f),
            (0.5f + (point.y - 0.5f) / crop - y).coerceIn(0f, 1f),
        )
    }

    override fun onInputSurface(request: SurfaceRequest) = guard {
        setUp()
        val texture = newTexture(GL_TEXTURE_EXTERNAL_OES)
        val frames = SurfaceTexture(texture).apply {
            setDefaultBufferSize(request.resolution.width, request.resolution.height)
        }
        val surface = Surface(frames)
        input = frames
        slip.forget()
        frames.setOnFrameAvailableListener({ guard { if (input === frames) draw(frames, texture) } }, handler)
        request.provideSurface(surface, executor) {
            if (input === frames) input = null
            surface.release()
            frames.release()
            guard {
                use(idle)
                glDeleteTextures(1, intArrayOf(texture), 0)
            }
        }
    }

    override fun onOutputSurface(output: SurfaceOutput) = guard {
        setUp()
        val surface = output.getSurface(executor) {
            guard {
                use(idle)
                outputs.remove(output)?.let { eglDestroySurface(display, it) }
            }
            output.close()
        }
        val window = eglCreateWindowSurface(display, config, surface, intArrayOf(EGL_NONE), 0)
        check(window != null && window != EGL_NO_SURFACE) { "No window surface: ${eglGetError()}" }
        outputs[output] = window
    }

    fun release() {
        // CameraX hands its surfaces back a moment after it lets go of the camera.
        handler.postDelayed({
            if (display != EGL_NO_DISPLAY) {
                eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
                outputs.forEach { (output, surface) ->
                    eglDestroySurface(display, surface)
                    output.close()
                }
                outputs.clear()
                eglDestroySurface(display, idle)
                eglDestroyContext(display, context)
                display = EGL_NO_DISPLAY
            }
            failed = true
            thread.quitSafely()
        }, 2000)
    }

    private fun draw(frames: SurfaceTexture, texture: Int) {
        use(idle)
        frames.updateTexImage()
        frames.getTransformMatrix(fromCamera)
        glActiveTexture(GL_TEXTURE0)
        glBindTexture(GL_TEXTURE_EXTERNAL_OES, texture)
        for ((output, surface) in outputs) {
            output.updateTransformMatrix(toOutput, fromCamera)
            val enlarged = crop
            steady(output.size.width, output.size.height, enlarged, frames.timestamp)
            if (!eglMakeCurrent(display, surface, surface, context)) {
                // The screen may be closing, but a viewfinder that stays black must be replaced.
                check(++missed < 60) { "Could not draw: ${eglGetError()}" }
                continue
            }
            missed = 0
            glViewport(0, 0, output.size.width, output.size.height)
            glUseProgram(picture)
            glUniform1f(glGetUniformLocation(picture, "crop"), enlarged)
            glUniform2f(glGetUniformLocation(picture, "shift"), shift.first, shift.second)
            fill(picture)
            EGLExt.eglPresentationTimeANDROID(display, surface, frames.timestamp)
            eglSwapBuffers(display, surface)
        }
    }

    /** Looks at the picture before it is moved, and decides how far to move it. */
    private fun steady(width: Int, height: Int, enlarged: Float, time: Long) {
        val border = (1 - 1 / enlarged) / 2
        val seconds = (time - lastTime) / 1e9f
        lastTime = time
        if (border < 0.01f || seconds !in 0.001f..0.5f) {
            slip.forget()
            steadier = Steadier()
            shift = 0f to 0f
            return
        }
        val scale = SMALL.toFloat() / minOf(width, height)
        val columns = (width * scale).toInt()
        val rows = (height * scale).toInt()
        val point = source(orientation.rawPoint(anchor))
        val (x, y) = slip.measure(shrink(columns, rows), PhotoPoint(point.x, 1 - point.y))
        steadier.move(x / border, y / border, seconds)
        shift = steadier.x * border to steadier.y * border
    }

    /** Draws a small gray copy and reads it back. Its rows run from the bottom up. */
    private fun shrink(columns: Int, rows: Int): Plane {
        glBindFramebuffer(GL_FRAMEBUFFER, frameBuffer)
        glBindTexture(GL_TEXTURE_2D, smallTexture)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, columns, rows, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, smallTexture, 0)
        glViewport(0, 0, columns, rows)
        glUseProgram(small)
        glUniform1f(glGetUniformLocation(small, "crop"), 1f)
        glUniform2f(glGetUniformLocation(small, "shift"), 0f, 0f)
        glUniform2f(glGetUniformLocation(small, "pixel"), 1f / columns, 1f / rows)
        fill(small)
        val bytes = ByteBuffer.allocateDirect(columns * rows * 4)
        glReadPixels(0, 0, columns, rows, GL_RGBA, GL_UNSIGNED_BYTE, bytes)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        check(glGetError() == GL_NO_ERROR) { "Could not read the small picture" }
        return Plane(columns, rows, FloatArray(columns * rows) { (bytes[it * 4].toInt() and 255) / 255f })
    }

    private fun fill(program: Int) {
        glUniformMatrix4fv(glGetUniformLocation(program, "matrix"), 1, false, toOutput, 0)
        val position = glGetAttribLocation(program, "position")
        glEnableVertexAttribArray(position)
        glVertexAttribPointer(position, 2, GL_FLOAT, false, 0, CORNERS)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun setUp() {
        if (display != EGL_NO_DISPLAY) return
        val opened = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        check(eglInitialize(opened, IntArray(1), 0, IntArray(1), 0)) { "No EGL display" }
        val configs = arrayOfNulls<EGLConfig>(1)
        val wanted = intArrayOf(
            EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_RENDERABLE_TYPE, EGL_OPENGL_ES2_BIT,
            EGL_SURFACE_TYPE, EGL_WINDOW_BIT or EGL_PBUFFER_BIT, EGL_NONE,
        )
        check(eglChooseConfig(opened, wanted, 0, configs, 0, 1, IntArray(1), 0) && configs[0] != null) { "No EGL config" }
        config = configs[0]
        context = eglCreateContext(opened, config, EGL_NO_CONTEXT, intArrayOf(EGL_CONTEXT_CLIENT_VERSION, 2, EGL_NONE), 0)
        check(context != EGL_NO_CONTEXT) { "No EGL context" }
        idle = eglCreatePbufferSurface(opened, config, intArrayOf(EGL_WIDTH, 1, EGL_HEIGHT, 1, EGL_NONE), 0)
        display = opened
        use(idle)
        picture = program(PICTURE)
        small = program(GRAY)
        smallTexture = newTexture(GL_TEXTURE_2D)
        frameBuffer = IntArray(1).also { glGenFramebuffers(1, it, 0) }[0]
    }

    private fun use(surface: EGLSurface) =
        check(eglMakeCurrent(display, surface, surface, context)) { "Could not use a surface: ${eglGetError()}" }

    private fun newTexture(kind: Int): Int {
        val name = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(kind, name)
        glTexParameteri(kind, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(kind, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(kind, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(kind, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return name
    }

    private fun program(fragment: String): Int {
        val program = glCreateProgram()
        for ((kind, source) in listOf(GL_VERTEX_SHADER to CORNER, GL_FRAGMENT_SHADER to fragment)) {
            val shader = glCreateShader(kind)
            glShaderSource(shader, source)
            glCompileShader(shader)
            val done = IntArray(1).also { glGetShaderiv(shader, GL_COMPILE_STATUS, it, 0) }[0]
            check(done == GL_TRUE) { "Shader failed: ${glGetShaderInfoLog(shader)}" }
            glAttachShader(program, shader)
        }
        glLinkProgram(program)
        val linked = IntArray(1).also { glGetProgramiv(program, GL_LINK_STATUS, it, 0) }[0]
        check(linked == GL_TRUE) { "Program failed: ${glGetProgramInfoLog(program)}" }
        return program
    }

    private fun guard(action: () -> Unit) {
        if (failed) return
        try {
            action()
        } catch (error: RuntimeException) {
            failed = true
            onError(error)
        }
    }

    private companion object {
        /** The shorter side of the copy that slips are measured on. */
        const val SMALL = 160

        val CORNERS = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
            put(floatArrayOf(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f))
            rewind()
        }

        const val CORNER = """
            attribute vec2 position;
            uniform vec2 shift;
            uniform float crop;
            varying vec2 place;
            void main() {
                gl_Position = vec4(position * 2.0 - 1.0, 0.0, 1.0);
                place = 0.5 + (position - 0.5) / crop + shift;
            }
        """

        const val PICTURE = """#extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES camera;
            uniform mat4 matrix;
            varying vec2 place;
            void main() {
                gl_FragColor = texture2D(camera, (matrix * vec4(place, 0.0, 1.0)).xy);
            }
        """

        // Averages the area that each small pixel covers, or fine detail would shimmer and look like movement.
        const val GRAY = """#extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES camera;
            uniform mat4 matrix;
            uniform vec2 pixel;
            varying vec2 place;
            void main() {
                float sum = 0.0;
                for (int y = 0; y < 4; y++) for (int x = 0; x < 4; x++) {
                    vec2 spot = place + (vec2(float(x), float(y)) - 1.5) / 4.0 * pixel;
                    sum += dot(texture2D(camera, (matrix * vec4(spot, 0.0, 1.0)).xy).rgb, vec3(0.25, 0.5, 0.25));
                }
                gl_FragColor = vec4(vec3(sum / 16.0), 1.0);
            }
        """
    }
}
