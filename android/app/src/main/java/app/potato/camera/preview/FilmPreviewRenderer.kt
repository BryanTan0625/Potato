package app.potato.camera.preview

import android.graphics.Color
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import app.potato.camera.camera.PhotoRatio
import app.potato.camera.camera.computeCenterCropScale
import app.potato.camera.camera.fitAspectRect
import uniffi.potato_core.PreviewLut
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * OpenGL ES 3.0 live film viewfinder renderer.
 *
 * Matches the Rust `potato-core` physical pipeline 1:1:
 * Phone sRGB -> de-process to scene light -> exposure vignette & halation ->
 * log2 encode -> Stage-1 RGBA16F 3D LUT (negative/slide dye densities) ->
 * per-layer density-dependent grain -> Stage-2 RGBA16F 3D LUT (dyes -> scan/print -> sRGB).
 */
class FilmPreviewRenderer(
    private val onSurfaceTexture: (SurfaceTexture) -> Unit,
    private val requestRender: () -> Unit,
) : GLSurfaceView.Renderer {

    private val main = Handler(Looper.getMainLooper())
    private var program = 0
    private var oesTex = 0
    private var lut1Tex = 0
    private var lut2Tex = 0
    private var surfaceTexture: SurfaceTexture? = null
    private val texMatrix = FloatArray(16)

    private var surfaceW = 1080
    private var surfaceH = 1440

    @Volatile private var targetAspect = PhotoRatio.DEFAULT.portraitAspect
    @Volatile private var sourceAspect = 0.75f
    @Volatile private var bgR = 0.055f
    @Volatile private var bgG = 0.051f
    @Volatile private var bgB = 0.047f
    @Volatile private var cornerRadiusPx = 0f

    // Uniform locations
    private var aPos = 0
    private var uTexMatrix = 0
    private var uCropScale = 0
    private var uCamera = 0
    private var uLut1 = 0
    private var uLut2 = 0
    private var uHasLut = 0
    private var uLutSize = 0
    private var uLogMin = 0
    private var uLogMax = 0
    private var uMonochrome = 0
    private var uHalationAmount = 0
    private var uHalationThreshold = 0
    private var uHalationRadius = 0
    private var uHalationTint = 0
    private var uVignette = 0
    private var uGrainSize = 0
    private var uGrainLayer = 0
    private var uGrainAmp = 0
    private var uGrainShared = 0
    private var uResolution = 0
    private var uTime = 0
    private var uCornerRadius = 0
    private var uBgColor = 0

    // Pending / active film LUT state
    @Volatile private var pendingLut: PreviewLut? = null
    private var activeLut: PreviewLut? = null
    private var hasUploadedLut = false
    private var lutUploadBuffer: ByteBuffer? = null

    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    fun setFilmLut(lut: PreviewLut) {
        pendingLut = lut
        if (surfaceTexture != null) {
            requestRender()
        }
    }

    fun setTargetAspect(aspect: Float) {
        val clamped = aspect.coerceIn(0.4f, 1.5f)
        if (abs(clamped - targetAspect) > 1e-4f) {
            targetAspect = clamped
            if (surfaceTexture != null) requestRender()
        }
    }

    fun setSourceAspect(aspect: Float) {
        val clamped = aspect.coerceIn(0.4f, 1.5f)
        if (abs(clamped - sourceAspect) > 1e-4f) {
            sourceAspect = clamped
            if (surfaceTexture != null) requestRender()
        }
    }

    fun setBackdropStyle(backgroundColorArgb: Int, cornerRadiusPx: Float) {
        val r = Color.red(backgroundColorArgb) / 255f
        val g = Color.green(backgroundColorArgb) / 255f
        val b = Color.blue(backgroundColorArgb) / 255f
        val radius = cornerRadiusPx.coerceAtLeast(0f)
        val changed = abs(r - bgR) > 1e-3f ||
            abs(g - bgG) > 1e-3f ||
            abs(b - bgB) > 1e-3f ||
            abs(radius - this.cornerRadiusPx) > 0.25f
        bgR = r
        bgG = g
        bgB = b
        this.cornerRadiusPx = radius
        if (changed && surfaceTexture != null) {
            requestRender()
        }
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        if (program != 0) {
            GLES30.glDeleteProgram(program)
            program = 0
        }
        if (oesTex != 0 || lut1Tex != 0 || lut2Tex != 0) {
            GLES30.glDeleteTextures(3, intArrayOf(oesTex, lut1Tex, lut2Tex), 0)
            oesTex = 0
            lut1Tex = 0
            lut2Tex = 0
        }
        program = runCatching { buildProgram(VERTEX, FRAGMENT) }
            .onFailure { Log.e("PotatoGL", "Film shader build failed; falling back to passthrough", it) }
            .getOrElse {
                runCatching { buildProgram(VERTEX, FRAGMENT_PASSTHROUGH) }
                    .onFailure { Log.e("PotatoGL", "Passthrough shader build failed", it) }
                    .getOrDefault(0)
            }
        aPos = if (program != 0) GLES30.glGetAttribLocation(program, "aPos") else -1
        uTexMatrix = if (program != 0) GLES30.glGetUniformLocation(program, "uTexMatrix") else -1
        uCropScale = if (program != 0) GLES30.glGetUniformLocation(program, "uCropScale") else -1
        uCamera = if (program != 0) GLES30.glGetUniformLocation(program, "uCamera") else -1
        uLut1 = if (program != 0) GLES30.glGetUniformLocation(program, "uLut1") else -1
        uLut2 = if (program != 0) GLES30.glGetUniformLocation(program, "uLut2") else -1
        uHasLut = if (program != 0) GLES30.glGetUniformLocation(program, "uHasLut") else -1
        uLutSize = if (program != 0) GLES30.glGetUniformLocation(program, "uLutSize") else -1
        uLogMin = if (program != 0) GLES30.glGetUniformLocation(program, "uLogMin") else -1
        uLogMax = if (program != 0) GLES30.glGetUniformLocation(program, "uLogMax") else -1
        uMonochrome = if (program != 0) GLES30.glGetUniformLocation(program, "uMonochrome") else -1
        uHalationAmount = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationAmount") else -1
        uHalationThreshold = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationThreshold") else -1
        uHalationRadius = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationRadius") else -1
        uHalationTint = if (program != 0) GLES30.glGetUniformLocation(program, "uHalationTint") else -1
        uVignette = if (program != 0) GLES30.glGetUniformLocation(program, "uVignette") else -1
        uGrainSize = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainSize") else -1
        uGrainLayer = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainLayer") else -1
        uGrainAmp = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainAmp") else -1
        uGrainShared = if (program != 0) GLES30.glGetUniformLocation(program, "uGrainShared") else -1
        uResolution = if (program != 0) GLES30.glGetUniformLocation(program, "uResolution") else -1
        uTime = if (program != 0) GLES30.glGetUniformLocation(program, "uTime") else -1
        uCornerRadius = if (program != 0) GLES30.glGetUniformLocation(program, "uCornerRadius") else -1
        uBgColor = if (program != 0) GLES30.glGetUniformLocation(program, "uBgColor") else -1

        val tex = IntArray(3)
        GLES30.glGenTextures(3, tex, 0)
        oesTex = tex[0]
        lut1Tex = tex[1]
        lut2Tex = tex[2]

        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
        GLES30.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)

        for (lutId in intArrayOf(lut1Tex, lut2Tex)) {
            GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lutId)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_3D, GLES30.GL_TEXTURE_WRAP_R, GLES30.GL_CLAMP_TO_EDGE)
        }

        hasUploadedLut = false
        if (pendingLut == null && activeLut != null) {
            pendingLut = activeLut
        }

        surfaceTexture?.release()
        val st = SurfaceTexture(oesTex)
        st.setOnFrameAvailableListener { requestRender() }
        surfaceTexture = st
        main.post { onSurfaceTexture(st) }
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        surfaceW = width.coerceAtLeast(1)
        surfaceH = height.coerceAtLeast(1)
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
    }

    override fun onDrawFrame(gl: GL10?) {
        if (program == 0) return
        val st = surfaceTexture ?: return
        try {
            st.updateTexImage()
        } catch (_: RuntimeException) {
            return
        }
        st.getTransformMatrix(texMatrix)

        pendingLut?.let { next ->
            pendingLut = null
            uploadLut3D(lut1Tex, next.size.toInt(), next.lut1Rgba16f)
            uploadLut3D(lut2Tex, next.size.toInt(), next.lut2Rgba16f)
            activeLut = next
            hasUploadedLut = true
        }

        // Clear full surface to theme background so aspect-ratio margins blend seamlessly
        GLES30.glViewport(0, 0, surfaceW, surfaceH)
        GLES30.glClearColor(bgR, bgG, bgB, 1f)
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)

        val (fitW, fitH) = fitAspectRect(surfaceW.toFloat(), surfaceH.toFloat(), targetAspect)
        val vpW = fitW.roundToInt().coerceIn(1, surfaceW)
        val vpH = fitH.roundToInt().coerceIn(1, surfaceH)
        val vpX = (surfaceW - vpW) / 2
        val vpY = (surfaceH - vpH) / 2
        GLES30.glViewport(vpX, vpY, vpW, vpH)

        val viewAspect = vpW.toFloat() / vpH.toFloat()
        val (cropX, cropY) = computeCenterCropScale(viewAspect, sourceAspect)

        GLES30.glUseProgram(program)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTex)
        GLES30.glUniform1i(uCamera, 0)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut1Tex)
        GLES30.glUniform1i(uLut1, 1)

        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, lut2Tex)
        GLES30.glUniform1i(uLut2, 2)

        GLES30.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0)
        GLES30.glUniform2f(uCropScale, cropX, cropY)
        GLES30.glUniform2f(uResolution, vpW.toFloat(), vpH.toFloat())
        GLES30.glUniform1f(uCornerRadius, cornerRadiusPx)
        GLES30.glUniform3f(uBgColor, bgR, bgG, bgB)
        // Quantize time to ~24 fps steps for authentic analog grain cadence
        val frameTick = ((SystemClock.uptimeMillis() / 42L) % 1024L).toFloat()
        GLES30.glUniform1f(uTime, frameTick)

        val lut = activeLut
        if (hasUploadedLut && lut != null) {
            GLES30.glUniform1i(uHasLut, 1)
            GLES30.glUniform1f(uLutSize, lut.size.toFloat())
            GLES30.glUniform1f(uLogMin, lut.logMin)
            GLES30.glUniform1f(uLogMax, lut.logMax)
            GLES30.glUniform1i(uMonochrome, if (lut.monochrome) 1 else 0)
            GLES30.glUniform1f(uHalationAmount, lut.halationAmount)
            GLES30.glUniform1f(uHalationThreshold, lut.halationThreshold)
            GLES30.glUniform1f(uHalationRadius, lut.halationRadius)
            GLES30.glUniform3f(uHalationTint, lut.halationTintR, lut.halationTintG, lut.halationTintB)
            GLES30.glUniform1f(uVignette, lut.vignetteAmount)
            GLES30.glUniform1f(uGrainSize, lut.grainSize)
            GLES30.glUniform3f(uGrainLayer, lut.grainLayerR, lut.grainLayerG, lut.grainLayerB)
            GLES30.glUniform3f(uGrainAmp, lut.grainAmpR, lut.grainAmpG, lut.grainAmpB)
            GLES30.glUniform1f(uGrainShared, lut.grainShared)
        } else {
            GLES30.glUniform1i(uHasLut, 0)
        }

        GLES30.glEnableVertexAttribArray(aPos)
        GLES30.glVertexAttribPointer(aPos, 2, GLES30.GL_FLOAT, false, 0, quad)
        GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        GLES30.glDisableVertexAttribArray(aPos)
    }

    private fun uploadLut3D(texId: Int, dim: Int, rgba16fBytes: ByteArray) {
        val needed = rgba16fBytes.size
        val buf = lutUploadBuffer?.takeIf { it.capacity() == needed }
            ?: ByteBuffer.allocateDirect(needed).order(ByteOrder.nativeOrder()).also { lutUploadBuffer = it }
        buf.clear()
        buf.put(rgba16fBytes)
        buf.position(0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_3D, texId)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage3D(
            GLES30.GL_TEXTURE_3D,
            0,
            GLES30.GL_RGBA16F,
            dim,
            dim,
            dim,
            0,
            GLES30.GL_RGBA,
            GLES30.GL_HALF_FLOAT,
            buf,
        )
    }

    /** Releases EGL textures, shader program, SurfaceTexture, and LUT staging buffer on GL thread. */
    fun release() {
        runCatching { surfaceTexture?.release() }
        surfaceTexture = null
        if (program != 0) {
            runCatching { GLES30.glDeleteProgram(program) }
            program = 0
        }
        if (oesTex != 0 || lut1Tex != 0 || lut2Tex != 0) {
            runCatching { GLES30.glDeleteTextures(3, intArrayOf(oesTex, lut1Tex, lut2Tex), 0) }
            oesTex = 0
            lut1Tex = 0
            lut2Tex = 0
        }
        lutUploadBuffer = null
        hasUploadedLut = false
    }

    private fun buildProgram(vs: String, fs: String): Int {
        fun compile(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) {
                val log = GLES30.glGetShaderInfoLog(s)
                GLES30.glDeleteShader(s)
                throw IllegalStateException("Shader compile failed: $log")
            }
            return s
        }
        val vsId = compile(GLES30.GL_VERTEX_SHADER, vs)
        val fsId = compile(GLES30.GL_FRAGMENT_SHADER, fs)
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, vsId)
        GLES30.glAttachShader(p, fsId)
        GLES30.glLinkProgram(p)
        GLES30.glDetachShader(p, vsId)
        GLES30.glDetachShader(p, fsId)
        GLES30.glDeleteShader(vsId)
        GLES30.glDeleteShader(fsId)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) {
            val log = GLES30.glGetProgramInfoLog(p)
            GLES30.glDeleteProgram(p)
            Log.e("PotatoGL", "Link failed: $log")
            throw IllegalStateException("GL program link failed: $log")
        }
        return p
    }

    companion object {
        private const val VERTEX = """#version 300 es
in vec2 aPos;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
out vec2 vCamUv;
out vec2 vScreenUv;
void main() {
    vec2 uv = aPos * 0.5 + 0.5;
    vScreenUv = uv;
    vec2 croppedUv = (uv - 0.5) * uCropScale + 0.5;
    vCamUv = (uTexMatrix * vec4(croppedUv, 0.0, 1.0)).xy;
    gl_Position = vec4(aPos, 0.0, 1.0);
}"""

        private const val FRAGMENT = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision highp float;
precision highp sampler3D;

uniform samplerExternalOES uCamera;
uniform sampler3D uLut1;
uniform sampler3D uLut2;
uniform mat4 uTexMatrix;
uniform vec2 uCropScale;
uniform int uHasLut;
uniform float uLutSize;
uniform float uLogMin;
uniform float uLogMax;
uniform int uMonochrome;
uniform float uHalationAmount;
uniform float uHalationThreshold;
uniform float uHalationRadius;
uniform vec3 uHalationTint;
uniform float uVignette;
uniform float uGrainSize;
uniform vec3 uGrainLayer;
uniform vec3 uGrainAmp;
uniform float uGrainShared;
uniform vec2 uResolution;
uniform float uTime;
uniform float uCornerRadius;
uniform vec3 uBgColor;

in vec2 vCamUv;
in vec2 vScreenUv;
out vec4 fragColor;

vec3 srgbToLinear(vec3 c) {
    c = clamp(c, 0.0, 1.0);
    vec3 lo = c / 12.92;
    vec3 hi = pow((c + 0.055) / 1.055, vec3(2.4));
    return mix(lo, hi, step(vec3(0.04045), c));
}

// Exact tetrahedral 3D LUT interpolation matching Rust `Lut3DFloat::sample_tetra`.
vec3 sampleTetra(sampler3D lut, vec3 c, float dim) {
    vec3 scaled = clamp(c, 0.0, 1.0) * (dim - 1.0);
    ivec3 p0 = min(ivec3(floor(scaled)), ivec3(int(dim) - 2));
    vec3 f = scaled - vec3(p0);
    vec3 c000 = texelFetch(lut, p0, 0).rgb;
    vec3 c111 = texelFetch(lut, p0 + ivec3(1, 1, 1), 0).rgb;
    float w1, w2, w3;
    vec3 ca, cb;
    if (f.r >= f.g) {
        if (f.g >= f.b) {
            w1 = f.r - f.g; ca = texelFetch(lut, p0 + ivec3(1, 0, 0), 0).rgb;
            w2 = f.g - f.b; cb = texelFetch(lut, p0 + ivec3(1, 1, 0), 0).rgb;
            w3 = f.b;
        } else if (f.r >= f.b) {
            w1 = f.r - f.b; ca = texelFetch(lut, p0 + ivec3(1, 0, 0), 0).rgb;
            w2 = f.b - f.g; cb = texelFetch(lut, p0 + ivec3(1, 0, 1), 0).rgb;
            w3 = f.g;
        } else {
            w1 = f.b - f.r; ca = texelFetch(lut, p0 + ivec3(0, 0, 1), 0).rgb;
            w2 = f.r - f.g; cb = texelFetch(lut, p0 + ivec3(1, 0, 1), 0).rgb;
            w3 = f.g;
        }
    } else if (f.r >= f.b) {
        w1 = f.g - f.r; ca = texelFetch(lut, p0 + ivec3(0, 1, 0), 0).rgb;
        w2 = f.r - f.b; cb = texelFetch(lut, p0 + ivec3(1, 1, 0), 0).rgb;
        w3 = f.b;
    } else if (f.g >= f.b) {
        w1 = f.g - f.b; ca = texelFetch(lut, p0 + ivec3(0, 1, 0), 0).rgb;
        w2 = f.b - f.r; cb = texelFetch(lut, p0 + ivec3(0, 1, 1), 0).rgb;
        w3 = f.r;
    } else {
        w1 = f.b - f.g; ca = texelFetch(lut, p0 + ivec3(0, 0, 1), 0).rgb;
        w2 = f.g - f.r; cb = texelFetch(lut, p0 + ivec3(0, 1, 1), 0).rgb;
        w3 = f.r;
    }
    float w0 = 1.0 - (w1 + w2 + w3);
    return w0 * c000 + w1 * ca + w2 * cb + w3 * c111;
}

// Mirrors Rust `color::inverse_display_tone` + `desaturate_isp`
float invDisplayTone(float y) {
    const float k = 0.55;
    const float w = 4.0;
    const float c = 1.0 - (1.0 - k) / (w - k);
    y = max(y, 0.0);
    if (y <= k) return y;
    float u = min((y - k) / (1.0 - k), 1.0);
    return k + (1.0 - k) * u / (1.0 - c * u);
}

vec3 deprocess(vec3 srgb) {
    vec3 lin = srgbToLinear(srgb);
    vec3 expLin = vec3(invDisplayTone(lin.r), invDisplayTone(lin.g), invDisplayTone(lin.b));
    float y = dot(expLin, vec3(0.2126, 0.7152, 0.0722));
    return max(vec3(y) + (expLin - vec3(y)) * 0.88, 0.0);
}

float highlightEnergy(vec2 uv, float thresh) {
    vec3 s = deprocess(texture(uCamera, clamp(uv, 0.001, 0.999)).rgb);
    float luma = dot(s, vec3(0.2126, 0.7152, 0.0722));
    float peak = 0.5 * luma + 0.5 * max(s.r, max(s.g, s.b));
    float ex = max(peak - thresh, 0.0);
    return ex / (1.0 + ex * 0.25);
}

float hash12(vec2 p) {
    vec3 p3 = fract(vec3(p.xyx) * 0.1031);
    p3 += dot(p3, p3.yzx + 33.33);
    return fract((p3.x + p3.y) * p3.z);
}

float valueNoise(vec2 p) {
    vec2 i = floor(p);
    vec2 f = fract(p);
    vec2 u = f * f * (3.0 - 2.0 * f);
    float a = hash12(i);
    float b = hash12(i + vec2(1.0, 0.0));
    float c = hash12(i + vec2(0.0, 1.0));
    float d = hash12(i + vec2(1.0, 1.0));
    return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
}

vec3 applyRoundedCorners(vec3 rgb) {
    if (uCornerRadius > 0.5) {
        vec2 halfSize = uResolution * 0.5;
        vec2 p = abs((vScreenUv - 0.5) * uResolution) - (halfSize - vec2(uCornerRadius));
        if (p.x > 0.0 && p.y > 0.0) {
            float dist = length(p) - uCornerRadius;
            float mask = 1.0 - smoothstep(-0.75, 0.75, dist);
            return mix(uBgColor, rgb, mask);
        }
    }
    return rgb;
}

void main() {
    vec3 camSrgb = texture(uCamera, vCamUv).rgb;
    if (uHasLut == 0) {
        fragColor = vec4(applyRoundedCorners(camSrgb), 1.0);
        return;
    }

    // 1. De-process phone ISP curve & saturation to approximate scene light
    vec3 scene = deprocess(camSrgb);

    // 2. Lens vignette in exposure domain (matching Rust aspect-normalized distance)
    float longEdge = max(uResolution.x, uResolution.y);
    float vFalloff = 1.0;
    if (uVignette > 0.0001) {
        vec2 aspect = uResolution / longEdge;
        vec2 d = (vScreenUv - 0.5) * 2.0 * aspect;
        vFalloff = clamp(1.0 - uVignette * dot(d, d) * 0.85, 0.25, 1.0);
        scene *= vFalloff;
    }

    // 3. 9-tap physical halation using screen-space aspect-corrected offsets transformed into camera UV space
    if (uHalationAmount > 0.0001) {
        vec2 pxScale = vec2(longEdge / max(uResolution.x, 1.0), longEdge / max(uResolution.y, 1.0));
        vec2 dx1 = (uTexMatrix * vec4(uHalationRadius * 0.75 * uCropScale.x * pxScale.x, 0.0, 0.0, 0.0)).xy;
        vec2 dy1 = (uTexMatrix * vec4(0.0, uHalationRadius * 0.75 * uCropScale.y * pxScale.y, 0.0, 0.0)).xy;
        vec2 dx2 = dx1 * 2.2;
        vec2 dy2 = dy1 * 2.2;
        float glow = highlightEnergy(vCamUv, uHalationThreshold) * 0.20;
        glow += highlightEnergy(vCamUv + dx1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv - dx1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv + dy1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv - dy1, uHalationThreshold) * 0.12;
        glow += highlightEnergy(vCamUv + dx2 + dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv - dx2 + dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv + dx2 - dy2, uHalationThreshold) * 0.08;
        glow += highlightEnergy(vCamUv - dx2 - dy2, uHalationThreshold) * 0.08;
        scene += uHalationTint * (glow * vFalloff * uHalationAmount);
    }

    // 4. Log2 exposure encode -> Stage-1 LUT (normalised dye-layer densities)
    vec3 logCoord = clamp((log2(max(scene, vec3(1e-9)) / 0.18) - uLogMin) / (uLogMax - uLogMin), 0.0, 1.0);
    vec3 dn = sampleTetra(uLut1, logCoord, uLutSize);

    // 5. Per-layer density-dependent film grain (Selwyn σ ∝ √D) before print/scan
    if (uGrainAmp.r + uGrainAmp.g + uGrainAmp.b > 0.0001) {
        float grainScale = (2400.0 / longEdge) / max(uGrainSize, 0.25);
        vec2 gp = vScreenUv * uResolution * grainScale + vec2(uTime * 17.13, uTime * 31.7);
        float sharedN = valueNoise(gp * 0.6 + vec2(37.1, 11.7)) * 2.0 - 1.0;
        float wFine = sqrt(1.0 - clamp(uGrainShared, 0.0, 1.0));
        float wShared = sqrt(clamp(uGrainShared, 0.0, 1.0));
        if (uMonochrome != 0) {
            float fine = valueNoise(gp) * 2.0 - 1.0;
            float n = fine * wFine + sharedN * wShared;
            dn += vec3(n * uGrainAmp.r * sqrt(max(dn.r, 0.0) + 0.02));
        } else {
            vec3 invL = 1.0 / max(uGrainLayer, vec3(0.2));
            float fineR = valueNoise(gp * invL.r) * 2.0 - 1.0;
            float fineG = valueNoise(gp * invL.g + vec2(71.3, 26.38)) * 2.0 - 1.0;
            float fineB = valueNoise(gp * invL.b + vec2(142.6, 52.76)) * 2.0 - 1.0;
            vec3 n = vec3(fineR, fineG, fineB) * wFine + vec3(sharedN) * wShared;
            dn += n * uGrainAmp * sqrt(max(dn, vec3(0.0)) + 0.02);
        }
    }

    // 6. Stage-2 LUT (dye spectra -> scan / print / light-box -> display sRGB)
    vec3 srgb = sampleTetra(uLut2, dn, uLutSize);
    fragColor = vec4(applyRoundedCorners(clamp(srgb, 0.0, 1.0)), 1.0);
}"""

        private const val FRAGMENT_PASSTHROUGH = """#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES uCamera;
in vec2 vCamUv;
out vec4 fragColor;
void main() {
    fragColor = vec4(texture(uCamera, vCamUv).rgb, 1.0);
}"""
    }
}
