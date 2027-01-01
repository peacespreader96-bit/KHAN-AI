package com.akhm.app.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * Zero-bloat offline Storyboard-to-MP4 generator using Android's hardware H.264 MediaCodec + MediaMuxer.
 * Turns any attached/generated image + optional caption into a smooth Ken Burns pan/zoom MP4 clip
 * completely offline on ANY Android phone (even 4 GB RAM).
 */
object StoryboardVideoMaker {
    private const val WIDTH = 720
    private const val HEIGHT = 720
    private const val FPS = 24
    private const val DURATION_SEC = 4
    private const val BITRATE = 2_000_000

    suspend fun createKenBurnsMp4(
        context: Context,
        imageFile: File,
        caption: String = ""
    ): Result<File> = withContext(Dispatchers.Default) {
        if (!imageFile.isFile || !imageFile.canRead()) {
            return@withContext Result.failure(IllegalArgumentException("Source image not found"))
        }
        val srcBitmap = BitmapFactory.decodeFile(imageFile.absolutePath)
            ?: return@withContext Result.failure(IllegalArgumentException("Unable to decode image"))

        val outDir = File(context.filesDir, "videos").apply { mkdirs() }
        val outFile = File(outDir, "khan_clip_${UUID.randomUUID()}.mp4")
        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, WIDTH, HEIGHT).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = codec.createInputSurface()
            codec.start()

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val bufferInfo = MediaCodec.BufferInfo()
            val totalFrames = FPS * DURATION_SEC

            val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = 28f
                setShadowLayer(6f, 0f, 2f, Color.BLACK)
            }
            val bgPaint = Paint().apply { color = Color.argb(140, 6, 9, 8) }

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) codec.signalEndOfInputStream()
                while (true) {
                    val outIdx = codec.dequeueOutputBuffer(bufferInfo, 10_000L)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (!endOfStream) break
                    } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        trackIndex = muxer.addTrack(codec.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    } else if (outIdx >= 0) {
                        val encoded = codec.getOutputBuffer(outIdx)
                        if (encoded != null && bufferInfo.size > 0 && muxerStarted) {
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(trackIndex, encoded, bufferInfo)
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break
                    }
                }
            }

            for (frame in 0 until totalFrames) {
                drainEncoder(false)
                val canvas: Canvas = surface.lockCanvas(null)
                try {
                    canvas.drawColor(Color.rgb(6, 9, 8))
                    val progress = frame.toFloat() / totalFrames.toFloat()
                    // Smooth 1.0x -> 1.15x Ken Burns zoom crop
                    val zoom = 1.0f + 0.15f * progress
                    val cropW = (srcBitmap.width / zoom).toInt().coerceAtLeast(1)
                    val cropH = (srcBitmap.height / zoom).toInt().coerceAtLeast(1)
                    val left = ((srcBitmap.width - cropW) * 0.5f).toInt()
                    val top = ((srcBitmap.height - cropH) * 0.5f).toInt()
                    canvas.drawBitmap(
                        srcBitmap,
                        Rect(left, top, left + cropW, top + cropH),
                        Rect(0, 0, WIDTH, HEIGHT),
                        null
                    )
                    if (caption.isNotBlank()) {
                        canvas.drawRect(0f, HEIGHT - 74f, WIDTH.toFloat(), HEIGHT.toFloat(), bgPaint)
                        canvas.drawText(caption.take(44), 24f, HEIGHT - 28f, textPaint)
                    }
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }
            }
            drainEncoder(true)
            Result.success(outFile)
        } catch (t: Throwable) {
            outFile.delete()
            Result.failure(t)
        } finally {
            srcBitmap.recycle()
            try { codec?.stop() } catch (_: Throwable) {}
            try { codec?.release() } catch (_: Throwable) {}
            try { if (muxerStarted) muxer?.stop() } catch (_: Throwable) {}
            try { muxer?.release() } catch (_: Throwable) {}
        }
    }
}
