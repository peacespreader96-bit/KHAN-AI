package com.akhm.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import com.akhm.app.util.AkhmValidators
import java.io.File
import java.io.FileOutputStream

data class PdfResult(
    val extractedText: String = "",
    val renderedPageImagePaths: List<String> = emptyList(),
    val pageCount: Int = 0,
    val capped: Boolean = false
)

/**
 * Zero-library PDF handler using Android's built-in PdfRenderer:
 * - API 35+: extracts text via built-in PdfRenderer.Page.getTextContents()
 * - API 28-34 or scanned PDFs: renders pages as 768 px max-edge images for vision (requires mmproj),
 *   with a strict page cap.
 */
object PdfProcessor {
    const val MAX_TEXT_PAGES = 20
    const val MAX_VISION_PAGES = 6
    const val PDF_VISION_MAX_EDGE = 768

    fun processPdf(
        context: Context,
        uri: Uri,
        hasVision: Boolean,
        maxEdgeLimit: Int = PDF_VISION_MAX_EDGE
    ): Result<PdfResult> = runCatching {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r")
            ?: error("Unable to open PDF file.")
        pfd.use { fd ->
            PdfRenderer(fd).use { renderer ->
                val totalPages = renderer.pageCount
                if (totalPages <= 0) error("PDF contains no pages.")

                // 1. Try Android 15+ (API 35) built-in text extraction first
                if (Build.VERSION.SDK_INT >= 35) {
                    val sb = StringBuilder()
                    val limit = totalPages.coerceAtMost(MAX_TEXT_PAGES)
                    for (i in 0 until limit) {
                        renderer.openPage(i).use { page ->
                            val textContents = runCatching { page.textContents }.getOrNull().orEmpty()
                            for (tc in textContents) {
                                if (sb.length < 16_000) sb.append(tc.text).append('\n')
                            }
                        }
                        if (sb.length >= 16_000) break
                    }
                    val text = sb.toString().trim()
                    if (text.isNotBlank()) {
                        return@runCatching PdfResult(
                            extractedText = AkhmValidators.truncateToCharBudget(text, 16_000),
                            pageCount = totalPages,
                            capped = totalPages > MAX_TEXT_PAGES
                        )
                    }
                }

                // 2. Fallback: render pages as images for Vision (requires mmproj)
                if (!hasVision) {
                    error("This Android version or scanned PDF needs a vision projector (mmproj) to read PDF pages as images.")
                }

                val attDir = File(context.filesDir, "attachments").apply { mkdirs() }
                val limit = totalPages.coerceAtMost(MAX_VISION_PAGES)
                val targetMaxEdge = PDF_VISION_MAX_EDGE.coerceAtMost(maxEdgeLimit.coerceAtLeast(256))
                val paths = mutableListOf<String>()
                val ts = System.currentTimeMillis()

                for (i in 0 until limit) {
                    renderer.openPage(i).use { page ->
                        val w = page.width.coerceAtLeast(1)
                        val h = page.height.coerceAtLeast(1)
                        val scale = targetMaxEdge.toFloat() / maxOf(w, h).toFloat()
                        val outW = ((w * scale).toInt().coerceAtLeast(64) / 2) * 2
                        val outH = ((h * scale).toInt().coerceAtLeast(64) / 2) * 2
                        val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.WHITE)
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            val outFile = File(attDir, "pdf_${ts}_p${i + 1}.jpg")
                            FileOutputStream(outFile).use { fos ->
                                bmp.compress(Bitmap.CompressFormat.JPEG, 88, fos)
                                fos.flush()
                            }
                            paths.add(outFile.absolutePath)
                        } finally {
                            bmp.recycle()
                        }
                    }
                }
                PdfResult(
                    renderedPageImagePaths = paths,
                    pageCount = totalPages,
                    capped = totalPages > MAX_VISION_PAGES
                )
            }
        }
    }
}
