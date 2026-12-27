package com.saine.pixeltune.presentation.components.lyrics

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.LruCache
import kotlinx.coroutines.yield
import kotlin.math.ceil
import kotlin.math.max

/**
 * Lightweight LRU bitmap cache storing `ALPHA_8` blurred glow masks (`0.75x`) for
 * Apple Music-style active syllable bloom in [com.saine.pixeltune.data.model.LyricsVisualTier.EXPRESSIVE].
 *
 * Uses 1 byte/pixel `ALPHA_8` masks (4x smaller than `ARGB_8888`), caps bitmap sides
 * at [MAX_BITMAP_SIDE_PX], budgets prewarming to [PREWARM_BUDGET_NANOS] (1.5 ms/chunk),
 * falls back gracefully if allocation fails, and recycles every bitmap on song change
 * or disposal.
 */
class LyricsGlyphMaskCache(
    maxBytes: Int = DEFAULT_MAX_BYTES
) {
    data class GlowMaskEntry(
        val bitmap: Bitmap,
        val padPx: Float,
        val scale: Float,
        val baselineFromTopPx: Float
    )

    private val cache = object : LruCache<String, GlowMaskEntry>(maxBytes) {
        override fun sizeOf(key: String, value: GlowMaskEntry): Int =
            value.bitmap.allocationByteCount.coerceAtLeast(1)

        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: GlowMaskEntry,
            newValue: GlowMaskEntry?
        ) {
            if (oldValue !== newValue && !oldValue.bitmap.isRecycled) {
                oldValue.bitmap.recycle()
            }
        }
    }

    private val failedKeys = HashSet<String>()
    private var lastFramePrewarmNanos = 0L

    fun getOrCreateGlowMask(
        text: String,
        textSizePx: Float,
        typeface: Typeface?,
        blurRadiusPx: Float,
        allowCreate: Boolean = true,
        letterSpacingEm: Float = 0f
    ): GlowMaskEntry? {
        if (text.isBlank() || textSizePx <= 1f || blurRadiusPx <= 0.5f) return null
        val key = buildKey(text, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
        cache.get(key)?.let { entry ->
            if (!entry.bitmap.isRecycled) return entry
            cache.remove(key)
        }
        if (!allowCreate || key in failedKeys) return null

        val entry = createGlowMask(text, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
        if (entry != null) {
            cache.put(key, entry)
        } else {
            failedKeys.add(key)
        }
        return entry
    }

    /**
     * Prewarms a batch of upcoming words within the 1.5 ms/frame CPU budget so first
     * active glow draws never spike a frame.
     */
    fun prewarmBatch(
        words: List<String>,
        textSizePx: Float,
        typeface: Typeface?,
        blurRadiusPx: Float,
        letterSpacingEm: Float = 0f
    ) {
        if (words.isEmpty()) return
        val startNanos = System.nanoTime()
        if (startNanos - lastFramePrewarmNanos < 8_000_000L) return
        lastFramePrewarmNanos = startNanos

        for (word in words) {
            if (word.isBlank()) continue
            val key = buildKey(word, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
            if (cache.get(key) != null || key in failedKeys) continue
            val entry = createGlowMask(word, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
            if (entry != null) {
                cache.put(key, entry)
            } else {
                failedKeys.add(key)
            }
            if (System.nanoTime() - startNanos >= PREWARM_BUDGET_NANOS) break
        }
    }

    /**
     * Cooperatively prewarms every token in [words], yielding after each 1.5 ms CPU chunk so
     * long lines complete without dropping later words or stalling the dispatcher.
     */
    suspend fun prewarmWordsYielding(
        words: List<String>,
        textSizePx: Float,
        typeface: Typeface?,
        blurRadiusPx: Float,
        letterSpacingEm: Float = 0f
    ) {
        if (words.isEmpty()) return
        var chunkStartNanos = System.nanoTime()
        for (word in words) {
            if (word.isBlank()) continue
            val key = buildKey(word, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
            if (cache.get(key) != null || key in failedKeys) continue
            val entry = createGlowMask(word, textSizePx, typeface, blurRadiusPx, letterSpacingEm)
            if (entry != null) {
                cache.put(key, entry)
            } else {
                failedKeys.add(key)
            }
            if (System.nanoTime() - chunkStartNanos >= PREWARM_BUDGET_NANOS) {
                yield()
                chunkStartNanos = System.nanoTime()
            }
        }
    }

    fun recycleAll() {
        cache.evictAll()
        failedKeys.clear()
    }

    private fun createGlowMask(
        text: String,
        textSizePx: Float,
        typeface: Typeface?,
        blurRadiusPx: Float,
        letterSpacingEm: Float
    ): GlowMaskEntry? {
        return try {
            val scaledTextSize = textSizePx * GLOW_SCALE
            val scaledBlur = (blurRadiusPx * GLOW_SCALE).coerceIn(1.5f, 28f)
            val pad = ceil(scaledBlur * BLUR_PAD_MULTIPLIER)

            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                this.textSize = scaledTextSize
                this.typeface = typeface ?: Typeface.DEFAULT_BOLD
                if (letterSpacingEm != 0f) {
                    this.letterSpacing = letterSpacingEm
                }
                // OUTER blur keeps the glyph interior completely empty so the active word stays razor-sharp.
                maskFilter = BlurMaskFilter(scaledBlur, BlurMaskFilter.Blur.OUTER)
            }
            val textWidth = paint.measureText(text).coerceAtLeast(1f)
            val fm = paint.fontMetrics
            val textHeight = (fm.descent - fm.ascent).coerceAtLeast(1f)

            val rawWidth = ceil(textWidth + pad * 2f).toInt().coerceAtLeast(2)
            val rawHeight = ceil(textHeight + pad * 2f).toInt().coerceAtLeast(2)
            val maxSide = max(rawWidth, rawHeight)
            if (maxSide > MAX_BITMAP_SIDE_PX) return null

            val bitmap = Bitmap.createBitmap(rawWidth, rawHeight, Bitmap.Config.ALPHA_8)
            val canvas = Canvas(bitmap)
            val drawBaselineY = pad - fm.ascent
            canvas.drawText(text, pad, drawBaselineY, paint)
            GlowMaskEntry(
                bitmap = bitmap,
                padPx = pad / GLOW_SCALE,
                scale = GLOW_SCALE,
                baselineFromTopPx = drawBaselineY / GLOW_SCALE
            )
        } catch (_: OutOfMemoryError) {
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildKey(
        text: String,
        textSizePx: Float,
        typeface: Typeface?,
        blurRadiusPx: Float,
        letterSpacingEm: Float
    ): String {
        val sizeBucket = textSizePx.toInt()
        val blurBucket = blurRadiusPx.toInt()
        val styleBucket = typeface?.style ?: 0
        val tfHash = typeface?.hashCode() ?: 0
        val lsBucket = (letterSpacingEm * 1000f).toInt()
        return "$sizeBucket|$blurBucket|$styleBucket|$tfHash|$lsBucket|$text"
    }

    companion object {
        private const val GLOW_SCALE = 0.75f
        private const val BLUR_PAD_MULTIPLIER = 2.8f
        private const val MAX_BITMAP_SIDE_PX = 2048
        private const val DEFAULT_MAX_BYTES = 6 * 1024 * 1024 // 6 MB cap for ALPHA_8 masks
        private const val PREWARM_BUDGET_NANOS = 1_500_000L // 1.5 ms per chunk budget
    }
}
