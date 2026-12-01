package com.solhelper

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min

/**
 * Conservative on-device card-glyph reader.
 *
 * ML Kit locates rank glyphs. A second, deliberately conservative pass compares
 * the small suit-glyph patch below each rank against locally rendered suit
 * templates. A suit is emitted only when the match is sufficiently strong;
 * otherwise the card remains unresolved and the cloud parser must verify it.
 * This avoids turning a red/black colour guess into a false suit.
 */
object LocalVision {
    data class CardHint(
        val rank: String,
        val suit: String?,
        val confidence: Float,
        val x: Float,
        val y: Float,
        val zone: String
    ) {
        fun asText(): String = "$rank${suit ?: "?"}@" +
            String.format(java.util.Locale.US, "%.3f,%.3f", x, y) +
            "[${String.format(java.util.Locale.US, "%.2f", confidence)}; $zone]"
    }

    private data class Template(val suit: String, val pixels: BooleanArray)
    private val rankPattern = Regex("^(A|[2-9]|10|J|Q|K)$", RegexOption.IGNORE_CASE)
    private const val GLYPH_SIZE = 24

    fun readCardHints(bitmap: Bitmap): List<CardHint> {
        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        return try {
            val result = Tasks.await(
                recognizer.process(InputImage.fromBitmap(bitmap, 0)),
                5, TimeUnit.SECONDS
            )
            val templates = makeTemplates()
            result.textBlocks.flatMap { block ->
                block.lines.flatMap { line ->
                    line.elements.mapNotNull { element ->
                        val rank = normalizeRank(element.text) ?: return@mapNotNull null
                        val bounds = element.boundingBox ?: return@mapNotNull null
                        val patch = suitPatch(bitmap, bounds) ?: return@mapNotNull null
                        val match = matchSuit(patch, templates)
                        patch.recycle()
                        val suit = match?.first?.takeIf { match.second >= 0.72f }
                        CardHint(
                            rank = rank,
                            suit = suit,
                            confidence = match?.second ?: 0f,
                            x = (bounds.centerX().toFloat() / bitmap.width).coerceIn(0f, 1f),
                            y = (bounds.centerY().toFloat() / bitmap.height).coerceIn(0f, 1f),
                            zone = zoneFor(bounds.centerX().toFloat() / bitmap.width,
                                bounds.centerY().toFloat() / bitmap.height)
                        )
                    }
                }
            }.distinctBy { "${it.rank}:${(it.x * 1000).toInt()}:${(it.y * 1000).toInt()}" }
        } finally {
            recognizer.close()
        }
    }

    private fun normalizeRank(raw: String): String? {
        val value = raw.trim().uppercase().replace('O', '0')
        if (!rankPattern.matches(value)) return null
        return value
    }

    // In common Klondike card faces, the suit pip sits directly below the rank
    // in the upper-left corner. We sample a conservative patch beneath the OCR box.
    private fun suitPatch(src: Bitmap, rank: Rect): Bitmap? {
        val h = max(rank.height(), 8)
        val left = max(0, rank.left - h / 5)
        val right = min(src.width, max(rank.right + h / 2, left + h))
        val top = max(0, rank.bottom - h / 12)
        val bottom = min(src.height, top + h)
        if (right - left < 4 || bottom - top < 4) return null
        val raw = Bitmap.createBitmap(src, left, top, right - left, bottom - top)
        val scaled = Bitmap.createScaledBitmap(raw, GLYPH_SIZE, GLYPH_SIZE, true)
        if (scaled !== raw) raw.recycle()
        return scaled
    }

    private fun makeTemplates(): List<Template> {
        val symbols = listOf("C" to "♣", "S" to "♠", "H" to "♥", "D" to "♦")
        return symbols.map { (suit, glyph) ->
            val b = Bitmap.createBitmap(GLYPH_SIZE, GLYPH_SIZE, Bitmap.Config.ARGB_8888)
            val c = Canvas(b)
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.BLACK
                textAlign = Paint.Align.CENTER
                textSize = 20f
                typeface = Typeface.create("serif", Typeface.BOLD)
            }
            val fm = p.fontMetrics
            c.drawText(glyph, GLYPH_SIZE / 2f, GLYPH_SIZE / 2f - (fm.ascent + fm.descent) / 2f, p)
            val mask = threshold(b)
            b.recycle()
            Template(suit, mask)
        }
    }

    private fun threshold(b: Bitmap): BooleanArray {
        val out = BooleanArray(GLYPH_SIZE * GLYPH_SIZE)
        val px = IntArray(out.size)
        b.getPixels(px, 0, GLYPH_SIZE, 0, 0, GLYPH_SIZE, GLYPH_SIZE)
        for (i in px.indices) {
            val col = px[i]
            val a = Color.alpha(col)
            val luminance = (Color.red(col) * 299 + Color.green(col) * 587 + Color.blue(col) * 114) / 1000
            out[i] = a > 70 && luminance < 150
        }
        return out
    }

    private fun matchSuit(patch: Bitmap, templates: List<Template>): Pair<String, Float>? {
        val observed = threshold(patch)
        // Ignore almost-empty/noisy patches rather than hallucinating a suit.
        val count = observed.count { it }
        if (count < 8 || count > 430) return null
        var bestSuit: String? = null
        var best = 0f
        var second = 0f
        for (template in templates) {
            var intersection = 0
            var union = 0
            for (i in observed.indices) {
                if (observed[i] && template.pixels[i]) intersection++
                if (observed[i] || template.pixels[i]) union++
            }
            val score = if (union == 0) 0f else intersection.toFloat() / union
            if (score > best) { second = best; best = score; bestSuit = template.suit }
            else if (score > second) second = score
        }
        // Require both a high overlap and separation from the runner-up.
        return if (bestSuit != null && best >= 0.72f && best - second >= 0.08f)
            bestSuit!! to best else null
    }

    private fun zoneFor(x: Float, y: Float): String = when {
        y < 0.28f && x < 0.58f -> "foundation-or-stock"
        y < 0.32f && x >= 0.58f -> "waste"
        else -> "tableau-${(x * 7f).toInt().coerceIn(0, 6) + 1}"
    }
}
