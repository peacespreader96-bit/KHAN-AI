package com.akhm.app.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Build
import android.os.IBinder
import android.media.ExifInterface
import com.akhm.app.AkhmNative
import com.akhm.app.TokenCallback
import com.akhm.sd.SdNative
import com.akhm.sd.SdProgressCallback
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Isolated :engine foreground service hosting both libakhm_llm.so and libakhm_sd.so.
 * If native inference crashes or is killed by Android LMK/OOM, only this process dies;
 * the UI process survives and restarts :engine cleanly.
 */
class EngineService : Service() {

    companion object {
        private const val CHANNEL_ID = "khan_engine_channel"
        private const val NOTIFICATION_ID = 7001
    }

    private val binder = object : IEngineService.Stub() {
        override fun ping(): Boolean = true

        override fun llmLoad(
            modelPath: String,
            mmprojPath: String,
            nCtx: Int,
            nThreads: Int,
            nThreadsBatch: Int,
            useMmap: Boolean,
            nBatch: Int,
            nUbatch: Int,
            pollLevel: Int,
            pinGenCluster: Boolean,
            pinBatchCluster: Boolean,
            batchAllowLittle: Boolean,
            visionMaxTokens: Int
        ): Boolean {
            promoteToForeground("Loading model…")
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmLoad(
                modelPath, mmprojPath, nCtx, nThreads, nThreadsBatch,
                useMmap, nBatch, nUbatch, pollLevel, pinGenCluster,
                pinBatchCluster, batchAllowLittle, visionMaxTokens
            )
        }

        override fun llmUnload() {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmUnload()
        }

        override fun llmTrimCache() {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmTrimCache()
        }

        override fun llmStop(genId: Long) {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmStop(genId)
        }

        override fun llmCancelLoad() {
            if (AkhmNative.llmAvailable) AkhmNative.nativeLlmCancelLoad()
        }

        override fun llmUpdateTuning(
            nThreads: Int,
            nThreadsBatch: Int,
            pollLevel: Int,
            pinGenCluster: Boolean,
            pinBatchCluster: Boolean,
            batchAllowLittle: Boolean
        ): Boolean {
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmUpdateTuning(
                nThreads, nThreadsBatch, pollLevel, pinGenCluster, pinBatchCluster, batchAllowLittle
            )
        }

        override fun llmPredecodeSystemUtf8(promptUtf8: ByteArray): Boolean {
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmPredecodeSystemUtf8(promptUtf8)
        }

        override fun llmSaveChatState(filePath: String, modelFingerprint: String): Boolean {
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmSaveChatState(filePath, modelFingerprint)
        }

        override fun llmLoadChatState(filePath: String, modelFingerprint: String): Boolean {
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmLoadChatState(filePath, modelFingerprint)
        }

        override fun llmModelInfoJsonUtf8(): ByteArray {
            if (!AkhmNative.llmAvailable) return ByteArray(0)
            return AkhmNative.nativeLlmModelInfoJsonUtf8()
        }

        override fun llmLastPromptOpenedThink(): Boolean {
            if (!AkhmNative.llmAvailable) return false
            return AkhmNative.nativeLlmLastPromptOpenedThink()
        }

        override fun llmLastMetrics(): FloatArray {
            if (!AkhmNative.llmAvailable) return FloatArray(9)
            return AkhmNative.nativeLlmLastMetrics()
        }

        override fun llmLastErrorUtf8(): ByteArray {
            if (!AkhmNative.llmAvailable) return "LLM native library unavailable".toByteArray()
            return AkhmNative.nativeLlmLastErrorUtf8()
        }

        override fun llmCountTokensUtf8(textUtf8: ByteArray): Int {
            if (!AkhmNative.llmAvailable) return 0
            return AkhmNative.nativeLlmCountTokensUtf8(textUtf8)
        }

        override fun llmFormatChatUtf8(
            roles: Array<String>,
            contents: Array<String>,
            addAssistant: Boolean,
            enableThinking: Boolean
        ): ByteArray {
            if (!AkhmNative.llmAvailable) return ByteArray(0)
            val roleBytes = Array(roles.size) { roles[it].toByteArray(Charsets.UTF_8) }
            val contentBytes = Array(contents.size) { contents[it].toByteArray(Charsets.UTF_8) }
            return AkhmNative.nativeLlmFormatChatUtf8(roleBytes, contentBytes, addAssistant, enableThinking)
        }

        override fun llmGenerateUtf8(
            genId: Long,
            promptUtf8: ByteArray,
            imagePaths: Array<String>?,
            imageMaxEdges: IntArray?,
            enableThinking: Boolean,
            reasoningBudget: Int,
            maxTokens: Int,
            temp: Float,
            topP: Float,
            topK: Int,
            repeatPenalty: Float,
            enableSpecNgram: Boolean,
            systemKeepTokens: Int,
            callback: IEngineCallback?
        ): Float {
            promoteToForeground("Generating reply…")
            if (!AkhmNative.llmAvailable) return -1f

            val paths = imagePaths ?: emptyArray()
            val maxEdges = imageMaxEdges ?: IntArray(paths.size) { 512 }
            val rgbBuffers = arrayOfNulls<ByteBuffer>(paths.size)
            val widths = IntArray(paths.size)
            val heights = IntArray(paths.size)

            for (i in paths.indices) {
                val decoded = decodeImageToRgbBuffer(paths[i], maxEdges.getOrElse(i) { 512 })
                if (decoded != null) {
                    rgbBuffers[i] = decoded.rgb
                    widths[i] = decoded.width
                    heights[i] = decoded.height
                }
            }

            val cb = TokenCallback { bytes ->
                if (callback != null) {
                    runCatching { callback.onTokenUtf8(genId, bytes) }
                }
            }

            return AkhmNative.nativeLlmGenerateUtf8(
                genId, promptUtf8, paths, rgbBuffers, widths, heights,
                enableThinking, reasoningBudget, maxTokens, temp, topP, topK,
                repeatPenalty, enableSpecNgram, systemKeepTokens, cb
            )
        }

        override fun sdLoad(
            modelPath: String,
            diffusionModelPath: String,
            vaePath: String,
            taesdPath: String,
            clipLPath: String,
            clipGPath: String,
            t5xxlPath: String,
            llmPath: String,
            nThreads: Int,
            convDirect: Boolean,
            flashAttn: Boolean,
            enableMmap: Boolean,
            maxRamMb: Int
        ): Boolean {
            promoteToForeground("Loading image model…")
            if (!SdNative.sdAvailable) return false
            return SdNative.nativeSdLoad(
                modelPath, diffusionModelPath, vaePath, taesdPath,
                clipLPath, clipGPath, t5xxlPath, llmPath,
                nThreads, convDirect, flashAttn, enableMmap, maxRamMb
            )
        }

        override fun sdUnload() {
            if (SdNative.sdAvailable) SdNative.nativeSdUnload()
        }

        override fun sdCancel() {
            if (SdNative.sdAvailable) SdNative.nativeSdCancel()
        }

        override fun sdArchUtf8(): ByteArray {
            if (!SdNative.sdAvailable) return ByteArray(0)
            return SdNative.nativeSdArchUtf8()
        }

        override fun sdLoadTimeMs(): Double {
            if (!SdNative.sdAvailable) return 0.0
            return SdNative.nativeSdLoadTimeMs()
        }

        override fun sdLastErrorUtf8(): ByteArray {
            if (!SdNative.sdAvailable) return "Image engine library unavailable".toByteArray()
            return SdNative.nativeSdLastErrorUtf8()
        }

        override fun sdGenerateToFile(
            prompt: String,
            negativePrompt: String,
            width: Int,
            height: Int,
            steps: Int,
            cfgScale: Float,
            sampler: String,
            seed: Long,
            outPngPath: String,
            callback: IEngineCallback?
        ): String {
            promoteToForeground("Creating image…")
            val result = JSONObject()
            if (!SdNative.sdAvailable) {
                result.put("ok", false)
                result.put("error", "Image engine native library unavailable")
                return result.toString()
            }

            val outDims = IntArray(3)
            val outTimings = DoubleArray(2)
            val prog = SdProgressCallback { step, total, sec ->
                if (callback != null) {
                    runCatching { callback.onSdProgress(step, total, sec) }
                }
            }

            val rgb = SdNative.nativeSdGenerateRgb(
                prompt, negativePrompt, width, height, steps, cfgScale, sampler, seed,
                outDims, outTimings, prog
            )

            if (rgb == null || outDims[0] <= 0 || outDims[1] <= 0) {
                val err = SdNative.nativeSdLastErrorUtf8().toString(Charsets.UTF_8).ifBlank { "Image generation failed" }
                result.put("ok", false)
                result.put("error", err)
                return result.toString()
            }

            val w = outDims[0]
            val h = outDims[1]
            val c = outDims[2].coerceAtLeast(3)
            val saved = saveRgbToPng(rgb, w, h, c, File(outPngPath))
            if (!saved) {
                result.put("ok", false)
                result.put("error", "Could not save generated image to storage")
                return result.toString()
            }

            result.put("ok", true)
            result.put("path", outPngPath)
            result.put("width", w)
            result.put("height", h)
            result.put("secPerStep", outTimings[0])
            result.put("totalSec", outTimings[1])
            result.put("error", "")
            return result.toString()
        }

        override fun getEngineRssMb(): Long = readSelfRssMb()
    }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        promoteToForeground("On-device AI engine ready")
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onDestroy() {
        runCatching { if (AkhmNative.llmAvailable) AkhmNative.nativeLlmUnload() }
        runCatching { if (SdNative.sdAvailable) SdNative.nativeSdUnload() }
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "KHAN-AI Engine",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Runs local AI models privately on your phone"
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun promoteToForeground(text: String) {
        runCatching {
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif = builder
                .setContentTitle("KHAN-AI")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
                .setOngoing(true)
                .build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notif)
            }
        }
    }

    private data class DecodedRgb(val rgb: ByteBuffer, val width: Int, val height: Int)

    private fun decodeImageToRgbBuffer(path: String, maxEdge: Int): DecodedRgb? {
        val file = File(path)
        if (!file.exists()) return null
        val targetMax = maxEdge.coerceIn(128, 1024)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        val longest = max(bounds.outWidth, bounds.outHeight)
        var sample = 1
        while (longest / (sample * 2) >= targetMax) sample *= 2

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(path, opts) ?: return null
        val oriented = applyExifRotation(raw, path)
        val curLongest = max(oriented.width, oriented.height)
        val scaled = if (curLongest > targetMax) {
            val ratio = targetMax.toFloat() / curLongest.toFloat()
            val nw = (oriented.width * ratio).roundToInt().coerceAtLeast(1)
            val nh = (oriented.height * ratio).roundToInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(oriented, nw, nh, true).also {
                if (it !== oriented) oriented.recycle()
            }
        } else {
            oriented
        }

        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        scaled.recycle()

        val buf = ByteBuffer.allocateDirect(w * h * 3)
        for (px in pixels) {
            buf.put(((px shr 16) and 0xFF).toByte())
            buf.put(((px shr 8) and 0xFF).toByte())
            buf.put((px and 0xFF).toByte())
        }
        buf.rewind()
        return DecodedRgb(buf, w, h)
    }

    private fun applyExifRotation(bmp: Bitmap, path: String): Bitmap {
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            else -> return bmp
        }
        return runCatching {
            val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, matrix, true)
            if (rotated !== bmp) bmp.recycle()
            rotated
        }.getOrDefault(bmp)
    }

    private fun saveRgbToPng(rgb: ByteArray, width: Int, height: Int, channels: Int, outFile: File): Boolean {
        return runCatching {
            outFile.parentFile?.mkdirs()
            val pixels = IntArray(width * height)
            var src = 0
            for (i in pixels.indices) {
                val r = rgb.getOrElse(src) { 0 }.toInt() and 0xFF
                val g = rgb.getOrElse(src + 1) { 0 }.toInt() and 0xFF
                val b = rgb.getOrElse(src + 2) { 0 }.toInt() and 0xFF
                pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                src += channels
            }
            val bmp = Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 95, fos)
            }
            bmp.recycle()
            true
        }.getOrDefault(false)
    }

    private fun readSelfRssMb(): Long {
        return runCatching {
            val status = File("/proc/self/status").readText()
            val line = status.lineSequence().firstOrNull { it.startsWith("VmRSS:") } ?: return 0L
            val kb = line.replace(Regex("[^0-9]"), "").toLongOrNull() ?: 0L
            kb / 1024L
        }.getOrDefault(0L)
    }
}
