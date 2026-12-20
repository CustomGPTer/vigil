// SPDX-License-Identifier: GPL-3.0-only
// Vigil – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
package uk.jj.vigil.ui.settings

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Print
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.core.graphics.createBitmap
import androidx.core.graphics.withTranslation
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uk.jj.vigil.VigilApp
import uk.jj.vigil.core.SignDetails
import uk.jj.vigil.ui.components.PrimaryButton
import uk.jj.vigil.ui.components.QuietButton
import java.io.File
import java.io.FileOutputStream

/** Draws the sign. The same drawing is used for the preview on screen and for the printed page. */
object CctvSign {
    /** A4 in printer's points (1/72 inch). */
    const val PAGE_WIDTH = 595
    const val PAGE_HEIGHT = 842

    private const val YELLOW = 0xFFFFD400.toInt()

    fun draw(canvas: Canvas, details: SignDetails) {
        val w = PAGE_WIDTH.toFloat()
        val h = PAGE_HEIGHT.toFloat()
        val black = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
        canvas.drawColor(YELLOW)

        // Heavy border, inset so a home printer's margins do not clip it.
        val border = Paint(black).apply { style = Paint.Style.STROKE; strokeWidth = 10f }
        canvas.drawRoundRect(RectF(28f, 28f, w - 28f, h - 28f), 22f, 22f, border)

        drawCamera(canvas, centreX = w / 2, top = 62f, size = 240f, paint = black)

        val heading = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textAlign = Paint.Align.CENTER
            textSize = 150f
            letterSpacing = 0.04f
        }
        canvas.drawText("CCTV", w / 2, 432f, heading)
        heading.textSize = 46f
        heading.letterSpacing = 0.02f
        canvas.drawText("IN OPERATION", w / 2, 492f, heading)

        // The details panel: who runs it, why, and how to reach them.
        val panel = RectF(58f, 532f, w - 58f, h - 58f)
        canvas.drawRoundRect(panel, 16f, 16f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        val body = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.BLACK
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = 19f
        }
        val operator = details.operator.trim().ifEmpty { "the occupier" }
        val purpose = details.purpose.trim().trimEnd('.').ifEmpty { SignDetails.DEFAULT_PURPOSE }
        val lines = buildList {
            add("Images are being recorded for the purposes of $purpose.")
            add("This system is operated by $operator.")
            if (details.contact.isNotBlank()) add("For more information, contact ${details.contact.trim()}.")
        }
        val textWidth = (panel.width() - 48f).toInt()
        // Shrink the text a little at a time until everything fits the panel.
        var layouts: List<StaticLayout>
        while (true) {
            layouts = lines.map { line ->
                StaticLayout.Builder.obtain(line, 0, line.length, body, textWidth)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(0f, 1.15f)
                    .build()
            }
            val total = layouts.sumOf { it.height } + (layouts.size - 1) * 14
            if (total <= panel.height() - 40f || body.textSize <= 11f) break
            body.textSize -= 1f
        }
        val total = layouts.sumOf { it.height } + (layouts.size - 1) * 14
        var y = panel.top + (panel.height() - total) / 2
        for (layout in layouts) {
            canvas.withTranslation(panel.left + 24f, y) { layout.draw(this) }
            y += layout.height + 14
        }
    }

    /** A plain wall-camera pictogram: bracket, body, lens hood and lens. */
    private fun drawCamera(canvas: Canvas, centreX: Float, top: Float, size: Float, paint: Paint) {
        val s = size / 200f
        canvas.save()
        canvas.translate(centreX - 100f * s, top)
        canvas.scale(s, s)

        // Wall plate and arm.
        canvas.drawRoundRect(RectF(8f, 60f, 24f, 170f), 4f, 4f, paint)
        val arm = Path().apply {
            moveTo(24f, 140f); lineTo(84f, 140f); lineTo(84f, 112f); lineTo(100f, 112f)
            lineTo(100f, 156f); lineTo(24f, 156f); close()
        }
        canvas.drawPath(arm, paint)

        // Camera body, tilted down towards the ground.
        canvas.save()
        canvas.rotate(16f, 100f, 80f)
        canvas.drawRoundRect(RectF(40f, 48f, 170f, 112f), 12f, 12f, paint)
        // Hood over the lens end.
        canvas.drawRoundRect(RectF(120f, 38f, 192f, 58f), 6f, 6f, paint)
        // Lens: a yellow ring with a black centre.
        val ring = Paint(paint).apply { color = YELLOW }
        canvas.drawCircle(150f, 82f, 19f, ring)
        canvas.drawCircle(150f, 82f, 10f, paint)
        canvas.restore()
        canvas.restore()
    }

    /** The sign as a picture, for the on-screen preview. */
    fun preview(details: SignDetails, scale: Float = 1.5f): Bitmap {
        val bitmap = createBitmap((PAGE_WIDTH * scale).toInt(), (PAGE_HEIGHT * scale).toInt())
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        draw(canvas, details)
        return bitmap
    }

    /** Writes the sign as a one-page A4 PDF. */
    fun writePdf(details: SignDetails, target: File) {
        val document = PdfDocument()
        try {
            val page = document.startPage(PdfDocument.PageInfo.Builder(PAGE_WIDTH, PAGE_HEIGHT, 1).create())
            draw(page.canvas, details)
            document.finishPage(page)
            target.parentFile?.mkdirs()
            FileOutputStream(target).use { document.writeTo(it) }
        } finally {
            document.close()
        }
    }
}

/** Hands the finished PDF to Android's print screen. */
private class SignPrintAdapter(private val pdf: File) : PrintDocumentAdapter() {
    override fun onLayout(
        oldAttributes: PrintAttributes?, newAttributes: PrintAttributes?, cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback, extras: Bundle?,
    ) {
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }
        val info = PrintDocumentInfo.Builder("CCTV sign.pdf")
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(1)
            .build()
        callback.onLayoutFinished(info, oldAttributes != newAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>?, destination: ParcelFileDescriptor, cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback,
    ) {
        try {
            pdf.inputStream().use { input -> FileOutputStream(destination.fileDescriptor).use { input.copyTo(it) } }
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (e: Exception) {
            callback.onWriteFailed(e.message)
        }
    }
}

/** Make, preview, print or share a "CCTV in operation" sign. */
@Composable
fun CctvSignScreen(app: VigilApp, onBack: () -> Unit) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val details by app.settings.sign.collectAsStateWithLifecycle(initialValue = SignDetails())
    var problem by remember { mutableStateOf<String?>(null) }
    val picture = remember(details) { CctvSign.preview(details) }

    suspend fun pdf(): File = withContext(Dispatchers.IO) {
        File(File(context.cacheDir, "shared"), "CCTV sign.pdf").also { CctvSign.writePdf(details, it) }
    }

    SettingsScaffold("CCTV sign", onBack) {
        Text(
            "A sign tells visitors and passers-by they may be recorded, who by and why. In the UK you should put one up if a camera can see beyond your own boundary, and a business must.",
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp),
        )

        Image(
            picture.asImageBitmap(), contentDescription = "Preview of the sign",
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 36.dp)
                .aspectRatio(CctvSign.PAGE_WIDTH.toFloat() / CctvSign.PAGE_HEIGHT)
                .clip(MaterialTheme.shapes.small),
        )

        SettingsSection("What the sign says") {
            TextRow("Who operates the cameras", details.operator, { value -> scope.launch { app.settings.setSign(details.copy(operator = value)) } }, maxLength = 60, allowBlank = true)
            RowDivider()
            TextRow("Phone number or email for questions", details.contact, { value -> scope.launch { app.settings.setSign(details.copy(contact = value)) } }, maxLength = 60, allowBlank = true)
            RowDivider()
            TextRow("Why you are recording", details.purpose, { value -> scope.launch { app.settings.setSign(details.copy(purpose = value)) } }, maxLength = 120, singleLine = false, allowBlank = true)
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            PrimaryButton("Print", icon = Icons.Rounded.Print, modifier = Modifier.weight(1f), onClick = {
                scope.launch {
                    problem = null
                    val printed = runCatching {
                        val file = pdf()
                        val manager = (activity ?: error("No screen to print from")).getSystemService(Context.PRINT_SERVICE) as PrintManager
                        manager.print("CCTV sign", SignPrintAdapter(file), PrintAttributes.Builder().setMediaSize(PrintAttributes.MediaSize.ISO_A4).build())
                    }.isSuccess
                    if (!printed) problem = "Printing could not be started on this phone. Share the PDF instead."
                }
            })
            QuietButton("Share PDF", icon = Icons.Rounded.Share, modifier = Modifier.weight(1f), onClick = {
                scope.launch {
                    problem = null
                    val shared = runCatching {
                        val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", pdf())
                        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        send.clipData = ClipData.newRawUri("CCTV sign", uri)
                        context.startActivity(Intent.createChooser(send, "Share the sign").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }.isSuccess
                    if (!shared) problem = "The sign could not be shared."
                }
            })
        }
        problem?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 6.dp)) }
        Text(
            "Prints on one A4 page. Put it where people see it before they come into view of the camera.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp),
        )
    }
}
