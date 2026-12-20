package com.videoenhancer.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.content.Context
import android.graphics.Bitmap
import java.nio.FloatBuffer

/**
 * Real-ESRGAN (general-x4v3, compact) upscaler running through ONNX Runtime.
 * The frame is processed in fixed 128x128 tiles with an 8px margin so that
 * memory stays low and a fixed-input-size model also works.
 */
class Upscaler(ctx: Context, useNnapi: Boolean = false) : AutoCloseable {
    private val env = OrtEnvironment.getEnvironment()
    private val session: OrtSession
    private val inName: String

    companion object {
        const val MARGIN = 8     // overlap margin dropped from each side
    }

    private var T = 128          // tile size (read from the model if fixed)
    private var CORE = T - 2 * MARGIN

    init {
        val bytes = ctx.assets.open("model.onnx").use { it.readBytes() }
        fun cpuOpts() = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 8))
        }
        var s: OrtSession? = null
        if (useNnapi) {
            try {
                val o = OrtSession.SessionOptions()
                o.addNnapi()
                s = env.createSession(bytes, o)
            } catch (e: Throwable) {
                s = null
            }
        }
        session = s ?: env.createSession(bytes, cpuOpts())
        inName = session.inputNames.iterator().next()
        val shp = (session.inputInfo[inName]!!.info as TensorInfo).shape
        T = if (shp.size == 4 && shp[2] > 0) shp[2].toInt() else 192
        CORE = T - 2 * MARGIN
    }

    /** Returns the upscaled bitmap (model scale, normally 4x). */
    fun upscale(src: Bitmap, cancelled: () -> Boolean = { false }): Bitmap? {
        val w = src.width
        val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)

        var scale = 0
        var out: Bitmap? = null
        val plane = T * T
        val input = FloatArray(3 * plane)

        var ty = 0
        while (ty < h) {
            var tx = 0
            while (tx < w) {
                if (cancelled()) return null
                for (y in 0 until T) {
                    val sy = (ty - MARGIN + y).coerceIn(0, h - 1)
                    for (x in 0 until T) {
                        val sx = (tx - MARGIN + x).coerceIn(0, w - 1)
                        val p = px[sy * w + sx]
                        val i = y * T + x
                        input[i] = ((p shr 16) and 255) / 255f
                        input[plane + i] = ((p shr 8) and 255) / 255f
                        input[2 * plane + i] = (p and 255) / 255f
                    }
                }
                val tensor = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(input), longArrayOf(1, 3, T.toLong(), T.toLong())
                )
                val result = session.run(mapOf(inName to tensor))
                val ot = result.get(0) as OnnxTensor
                val shape = (ot.info as TensorInfo).shape
                val oh = shape[2].toInt()
                val ow = shape[3].toInt()
                if (scale == 0) {
                    scale = ow / T
                    out = Bitmap.createBitmap(w * scale, h * scale, Bitmap.Config.ARGB_8888)
                }
                val fb = ot.floatBuffer
                val oplane = oh * ow
                val cw = minOf(CORE, w - tx)
                val ch = minOf(CORE, h - ty)
                val tw = cw * scale
                val th = ch * scale
                val tile = IntArray(tw * th)
                for (y in 0 until th) {
                    val oy = MARGIN * scale + y
                    for (x in 0 until tw) {
                        val ox = MARGIN * scale + x
                        val i = oy * ow + ox
                        val r = (fb.get(i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                        val g = (fb.get(oplane + i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                        val b = (fb.get(2 * oplane + i).coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                        tile[y * tw + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
                out!!.setPixels(tile, 0, tw, tx * scale, ty * scale, tw, th)
                result.close()
                tensor.close()
                tx += CORE
            }
            ty += CORE
        }
        return out
    }

    override fun close() {
        session.close()
    }
}
