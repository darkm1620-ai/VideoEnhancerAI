package com.videoenhancer.ai

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

/**
 * Frames are pulled from the old video, upscaled by the AI model, scaled to the
 * exact target size, then encoded to H.264 and muxed together with the original audio.
 */
class VideoPipeline(private val ctx: Context) {

    class Cancelled : Exception()

    fun run(
        input: Uri,
        output: File,
        outW: Int,
        outH: Int,
        fps: Int,
        upscaler: Upscaler,
        onProgress: (done: Int, total: Int, secondsPerFrame: Double) -> Unit,
        cancelled: () -> Boolean
    ) {
        val mmr = MediaMetadataRetriever()
        mmr.setDataSource(ctx, input)
        val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
        val total = maxOf(1, (durationMs / 1000.0 * fps).toInt())

        if (output.exists()) output.delete()
        val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        // audio (AAC only; copied as is)
        var audioExtractor: MediaExtractor? = null
        var audioTrackOut = -1
        run {
            val ex = MediaExtractor()
            ex.setDataSource(ctx, input, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME) == "audio/mp4a-latm") {
                    ex.selectTrack(i)
                    audioTrackOut = muxer.addTrack(f)
                    audioExtractor = ex
                    break
                }
            }
            if (audioExtractor == null) ex.release()
        }

        val format = MediaFormat.createVideoFormat("video/avc", outW, outH).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, (outW.toLong() * outH * fps * 0.12).toInt().coerceIn(2_000_000, 30_000_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val codec = MediaCodec.createEncoderByType("video/avc")
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()

        val info = MediaCodec.BufferInfo()
        var videoTrackOut = -1
        var muxerStarted = false

        fun drain(untilEos: Boolean) {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, if (untilEos) 10_000 else 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> if (!untilEos) return
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        videoTrackOut = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                    idx >= 0 -> {
                        val buf = codec.getOutputBuffer(idx)!!
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && muxerStarted) {
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            muxer.writeSampleData(videoTrackOut, buf, info)
                        }
                        codec.releaseOutputBuffer(idx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    }
                }
            }
        }

        try {
            var last: Bitmap? = null
            for (n in 0 until total) {
                if (cancelled()) throw Cancelled()
                val t0 = System.nanoTime()
                val ptsUs = n * 1_000_000L / fps
                var frame = mmr.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frame == null) frame = last
                if (frame == null) continue
                last = frame

                val tw = Math.ceil(outW / 4.0).toInt().coerceAtLeast(16)
                val th = Math.ceil(outH / 4.0).toInt().coerceAtLeast(16)
                val feed = if (tw < frame.width && th < frame.height)
                    Bitmap.createScaledBitmap(frame, tw, th, true) else frame
                val up = upscaler.upscale(feed, cancelled) ?: throw Cancelled()
                val fit = Bitmap.createScaledBitmap(up, outW, outH, true)
                if (up !== fit) up.recycle()

                var inIdx = codec.dequeueInputBuffer(10_000)
                while (inIdx < 0) {
                    drain(false)
                    inIdx = codec.dequeueInputBuffer(10_000)
                }
                val image = codec.getInputImage(inIdx)!!
                fillImage(image, fit, outW, outH)
                codec.queueInputBuffer(inIdx, 0, outW * outH * 3 / 2, ptsUs, 0)
                fit.recycle()
                drain(false)

                val spf = (System.nanoTime() - t0) / 1e9
                onProgress(n + 1, total, spf)
            }

            var eosIdx = codec.dequeueInputBuffer(10_000)
            while (eosIdx < 0) {
                drain(false)
                eosIdx = codec.dequeueInputBuffer(10_000)
            }
            codec.queueInputBuffer(eosIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)

            val ax = audioExtractor
            if (ax != null && muxerStarted) {
                val buf = ByteBuffer.allocate(1 shl 20)
                val bi = MediaCodec.BufferInfo()
                while (true) {
                    val size = ax.readSampleData(buf, 0)
                    if (size < 0) break
                    bi.set(0, size, ax.sampleTime, if (ax.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(audioTrackOut, buf, bi)
                    ax.advance()
                }
            }
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { if (muxerStarted) muxer.stop() } catch (_: Exception) {}
            muxer.release()
            audioExtractor?.release()
            mmr.release()
        }
    }

    private fun fillImage(image: android.media.Image, bmp: Bitmap, w: Int, h: Int) {
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val yP = image.planes[0]
        val uP = image.planes[1]
        val vP = image.planes[2]
        val yB = yP.buffer
        val uB = uP.buffer
        val vB = vP.buffer
        for (y in 0 until h) {
            for (x in 0 until w) {
                val p = px[y * w + x]
                val r = (p shr 16) and 255
                val g = (p shr 8) and 255
                val b = p and 255
                val yy = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
                yB.put(y * yP.rowStride + x * yP.pixelStride, yy.coerceIn(0, 255).toByte())
            }
        }
        for (y in 0 until h / 2) {
            for (x in 0 until w / 2) {
                var r = 0; var g = 0; var b = 0
                for (dy in 0..1) for (dx in 0..1) {
                    val p = px[(y * 2 + dy) * w + (x * 2 + dx)]
                    r += (p shr 16) and 255
                    g += (p shr 8) and 255
                    b += p and 255
                }
                r /= 4; g /= 4; b /= 4
                val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
                val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
                uB.put(y * uP.rowStride + x * uP.pixelStride, u.coerceIn(0, 255).toByte())
                vB.put(y * vP.rowStride + x * vP.pixelStride, v.coerceIn(0, 255).toByte())
            }
        }
    }
}
