package com.saine.pixeltune.presentation.components.lyrics

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import coil.size.Size
import com.saine.pixeltune.data.model.LyricsVisualTier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.sin

/**
 * Apple Music-inspired album-art backdrop matching Morphe's `DynamicBackgroundView`.
 *
 * - [LyricsVisualTier.EXPRESSIVE]: Renders 3 drifting/rotating album-art layers into a tiny
 *   `24x48` `ARGB_8888` bitmap with a 2-pass separable box blur (`rx=2, ry=4`) at ~20 fps on
 *   [Dispatchers.Default], plus a subtle tinted AGSL aurora shimmer on API 33+.
 * - [LyricsVisualTier.BALANCED]: Renders a single calm blurred album-art tint frame per track
 *   (crossfading over 1000 ms on song changes, zero ongoing swirl or AGSL shader).
 * - [LyricsVisualTier.LITE] (or disabled): Static vertical theme gradient.
 */
@Composable
fun DynamicLyricsBackdrop(
    albumArtUri: String?,
    fallbackColor: Color,
    accentColor: Color,
    tertiaryColor: Color,
    isPlaying: Boolean,
    dynamicEnabled: Boolean,
    visualTier: LyricsVisualTier,
    modifier: Modifier = Modifier
) {
    val tierProfile = remember(visualTier) { LyricsMotionMath.tierVisualProfile(visualTier) }
    val useArtBackdrop = dynamicEnabled && visualTier != LyricsVisualTier.LITE && !albumArtUri.isNullOrBlank()

    if (!useArtBackdrop) {
        StaticGradientBackdrop(
            fallbackColor = fallbackColor,
            accentColor = accentColor,
            tertiaryColor = tertiaryColor,
            modifier = modifier
        )
        return
    }

    val context = LocalContext.current
    var currentArt by remember { mutableStateOf<Bitmap?>(null) }
    var previousArt by remember { mutableStateOf<Bitmap?>(null) }
    var crossfadeStartMs by remember { mutableLongStateOf(0L) }

    // Double-buffered 24x48 ARGB_8888 output bitmaps so the Draw pass never races the worker.
    val bufferA = remember { Bitmap.createBitmap(BUF_W, BUF_H, Bitmap.Config.ARGB_8888) }
    val bufferB = remember { Bitmap.createBitmap(BUF_W, BUF_H, Bitmap.Config.ARGB_8888) }
    val imageA = remember(bufferA) { bufferA.asImageBitmap() }
    val imageB = remember(bufferB) { bufferB.asImageBitmap() }
    val activeImageState = remember { mutableStateOf<ImageBitmap?>(null) }
    var hasActiveImage by remember { mutableStateOf(false) }
    var shimmerPhase by remember { mutableLongStateOf(0L) }

    DisposableEffect(Unit) {
        onDispose {
            if (!bufferA.isRecycled) bufferA.recycle()
            if (!bufferB.isRecycled) bufferB.recycle()
        }
    }

    // Load downscaled 48x48 software bitmap via Coil.
    LaunchedEffect(albumArtUri) {
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                val request = ImageRequest.Builder(context)
                    .data(albumArtUri)
                    .size(Size(ART_SIZE, ART_SIZE))
                    .allowHardware(false)
                    .allowRgb565(false)
                    .build()
                val result = context.imageLoader.execute(request)
                val drawable = (result as? SuccessResult)?.drawable
                val bmp = (drawable as? BitmapDrawable)?.bitmap ?: return@runCatching null
                Bitmap.createScaledBitmap(bmp, ART_SIZE, ART_SIZE, true)
            }.getOrNull()
        }
        if (loaded != null && !loaded.isRecycled) {
            previousArt = currentArt
            currentArt = loaded
            crossfadeStartMs = System.currentTimeMillis()
        }
    }

    // EXPRESSIVE: 20 fps swirling mesh. BALANCED: single static blurred frame (+ track crossfade).
    LaunchedEffect(currentArt, previousArt, isPlaying, tierProfile.animateBackdropSwirl) {
        val art = currentArt ?: return@LaunchedEffect
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val canvasA = AndroidCanvas(bufferA)
        val canvasB = AndroidCanvas(bufferB)
        val pixels = IntArray(BUF_W * BUF_H)
        val scratch = IntArray(BUF_W * BUF_H)
        var toggle = false
        var timeSec = if (tierProfile.animateBackdropSwirl) (shimmerPhase % 60_000L) / 1000f else 0f

        while (true) {
            val now = System.currentTimeMillis()
            val fadeFraction = if (previousArt != null && crossfadeStartMs > 0L) {
                ((now - crossfadeStartMs).toFloat() / CROSSFADE_DURATION_MS).coerceIn(0f, 1f)
            } else {
                1f
            }

            val targetBmp = if (toggle) bufferA else bufferB
            val targetCanvas = if (toggle) canvasA else canvasB
            val targetImage = if (toggle) imageA else imageB
            toggle = !toggle

            val rendered = withContext(Dispatchers.Default) {
                runCatching {
                    if (!targetBmp.isRecycled && !art.isRecycled) {
                        renderMeshFrame(
                            canvas = targetCanvas,
                            bitmap = targetBmp,
                            currentArt = art,
                            previousArt = previousArt?.takeIf { !it.isRecycled && fadeFraction < 1f },
                            fadeFraction = fadeFraction,
                            timeSec = if (tierProfile.animateBackdropSwirl) timeSec else 0f,
                            paint = paint,
                            pixels = pixels,
                            scratch = scratch
                        )
                        true
                    } else false
                }.getOrDefault(false)
            }
            if (rendered && !targetBmp.isRecycled) {
                activeImageState.value = targetImage
                if (!hasActiveImage) hasActiveImage = true
            }
            if (fadeFraction >= 1f && previousArt != null) {
                previousArt = null
            }

            if ((!isPlaying || !tierProfile.animateBackdropSwirl) && fadeFraction >= 1f) break
            delay(FRAME_INTERVAL_MS)
            if (tierProfile.animateBackdropSwirl) {
                timeSec += FRAME_INTERVAL_MS / 1000f
                shimmerPhase += FRAME_INTERVAL_MS
            }
        }
    }

    // Optional API 33+ AGSL tinted aurora shimmer strictly for EXPRESSIVE tier.
    val agslShader = remember(tierProfile.showAuroraShimmer) {
        if (tierProfile.showAuroraShimmer && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            runCatching { RuntimeShader(AURORA_AGSL) }.getOrNull()
        } else {
            null
        }
    }
    val agslBrush = remember(agslShader) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslShader != null) {
            ShaderBrush(agslShader)
        } else {
            null
        }
    }

    Box(modifier = modifier.fillMaxSize().background(fallbackColor)) {
        if (hasActiveImage) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val img = activeImageState.value ?: return@Canvas
                drawImage(
                    image = img,
                    srcOffset = IntOffset.Zero,
                    srcSize = IntSize(img.width, img.height),
                    dstOffset = IntOffset.Zero,
                    dstSize = IntSize(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1)),
                    filterQuality = FilterQuality.Medium
                )
                // Optional API 33+ tinted aurora shimmer in EXPRESSIVE mode.
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && agslShader != null && agslBrush != null) {
                    agslShader.setFloatUniform("iResolution", size.width.coerceAtLeast(1f), size.height.coerceAtLeast(1f))
                    agslShader.setFloatUniform("iTime", shimmerPhase / 1000f)
                    agslShader.setFloatUniform("iColorA", accentColor.red, accentColor.green, accentColor.blue)
                    agslShader.setFloatUniform("iColorB", tertiaryColor.red, tertiaryColor.green, tertiaryColor.blue)
                    drawRect(brush = agslBrush, alpha = 0.24f, blendMode = BlendMode.Screen)
                }
            }
        } else {
            StaticGradientBackdrop(
                fallbackColor = fallbackColor,
                accentColor = accentColor,
                tertiaryColor = tertiaryColor
            )
        }

        // Legibility scrim: lighter in EXPRESSIVE so swirling hues & aurora breathe vividly.
        val scrimColors = remember(fallbackColor, tierProfile.animateBackdropSwirl) {
            if (tierProfile.animateBackdropSwirl) {
                listOf(
                    fallbackColor.copy(alpha = 0.34f),
                    fallbackColor.copy(alpha = 0.18f),
                    fallbackColor.copy(alpha = 0.40f)
                )
            } else {
                listOf(
                    fallbackColor.copy(alpha = 0.44f),
                    fallbackColor.copy(alpha = 0.32f),
                    fallbackColor.copy(alpha = 0.50f)
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(colors = scrimColors))
        )
    }
}

@Composable
private fun StaticGradientBackdrop(
    fallbackColor: Color,
    accentColor: Color,
    tertiaryColor: Color,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        fallbackColor,
                        lerpColor(fallbackColor, accentColor, 0.14f),
                        lerpColor(fallbackColor, tertiaryColor, 0.10f),
                        fallbackColor
                    )
                )
            )
    )
}

private fun lerpColor(a: Color, b: Color, fraction: Float): Color {
    val t = fraction.coerceIn(0f, 1f)
    return Color(
        red = a.red + (b.red - a.red) * t,
        green = a.green + (b.green - a.green) * t,
        blue = a.blue + (b.blue - a.blue) * t,
        alpha = a.alpha + (b.alpha - a.alpha) * t
    )
}

private fun renderMeshFrame(
    canvas: AndroidCanvas,
    bitmap: Bitmap,
    currentArt: Bitmap,
    previousArt: Bitmap?,
    fadeFraction: Float,
    timeSec: Float,
    paint: Paint,
    pixels: IntArray,
    scratch: IntArray
) {
    canvas.drawColor(android.graphics.Color.rgb(18, 18, 22))

    if (previousArt != null) {
        drawArtLayers(canvas, previousArt, timeSec, paint, alphaInt = ((1f - fadeFraction) * 255f).toInt().coerceIn(0, 255))
        drawArtLayers(canvas, currentArt, timeSec, paint, alphaInt = (fadeFraction * 255f).toInt().coerceIn(0, 255))
    } else {
        drawArtLayers(canvas, currentArt, timeSec, paint, alphaInt = 255)
    }

    // 2-pass separable box blur (rx=2, ry=4) on tiny 24x48 buffer for silky liquid gradients.
    bitmap.getPixels(pixels, 0, BUF_W, 0, 0, BUF_W, BUF_H)
    boxBlurHorizontal(pixels, scratch, BUF_W, BUF_H, radius = 2)
    boxBlurVertical(scratch, pixels, BUF_W, BUF_H, radius = 4)
    boxBlurHorizontal(pixels, scratch, BUF_W, BUF_H, radius = 2)
    boxBlurVertical(scratch, pixels, BUF_W, BUF_H, radius = 4)
    bitmap.setPixels(pixels, 0, BUF_W, 0, 0, BUF_W, BUF_H)
}

private fun drawArtLayers(
    canvas: AndroidCanvas,
    art: Bitmap,
    timeSec: Float,
    paint: Paint,
    alphaInt: Int
) {
    val w = BUF_W.toFloat()
    val h = BUF_H.toFloat()
    val artW = art.width.toFloat()
    val artH = art.height.toFloat()

    // Layer 1: base clockwise swirl (timeSec == 0 yields a balanced static tint frame)
    canvas.save()
    paint.alpha = alphaInt
    canvas.translate(w * (0.5f + 0.20f * sin(timeSec * 0.28f)), h * (0.45f + 0.16f * cos(timeSec * 0.22f)))
    canvas.rotate(timeSec * 11.0f)
    canvas.scale(1.65f, 1.65f)
    canvas.drawBitmap(art, -artW / 2f, -artH / 2f, paint)
    canvas.restore()

    // Layer 2: counter-rotating upper accent lobe
    canvas.save()
    paint.alpha = (alphaInt * 0.68f).toInt().coerceIn(0, 255)
    canvas.translate(w * (0.35f + 0.28f * cos(timeSec * 0.21f)), h * (0.28f + 0.21f * sin(timeSec * 0.24f)))
    canvas.rotate(-timeSec * 13.5f + 120f)
    canvas.scale(1.38f, 1.58f)
    canvas.drawBitmap(art, -artW / 2f, -artH / 2f, paint)
    canvas.restore()

    // Layer 3: drifting lower warmth lobe
    canvas.save()
    paint.alpha = (alphaInt * 0.58f).toInt().coerceIn(0, 255)
    canvas.translate(w * (0.68f + 0.24f * sin(timeSec * 0.18f + 2f)), h * (0.76f + 0.17f * cos(timeSec * 0.16f)))
    canvas.rotate(timeSec * 9.0f + 240f)
    canvas.scale(1.48f, 1.38f)
    canvas.drawBitmap(art, -artW / 2f, -artH / 2f, paint)
    canvas.restore()
}

private fun boxBlurHorizontal(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
    val div = radius * 2 + 1
    for (y in 0 until h) {
        val rowOffset = y * w
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (i in -radius..radius) {
            val px = src[rowOffset + i.coerceIn(0, w - 1)]
            rSum += (px shr 16) and 0xFF
            gSum += (px shr 8) and 0xFF
            bSum += px and 0xFF
        }
        for (x in 0 until w) {
            dst[rowOffset + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
            val addPx = src[rowOffset + (x + radius + 1).coerceIn(0, w - 1)]
            val subPx = src[rowOffset + (x - radius).coerceIn(0, w - 1)]
            rSum += ((addPx shr 16) and 0xFF) - ((subPx shr 16) and 0xFF)
            gSum += ((addPx shr 8) and 0xFF) - ((subPx shr 8) and 0xFF)
            bSum += (addPx and 0xFF) - (subPx and 0xFF)
        }
    }
}

private fun boxBlurVertical(src: IntArray, dst: IntArray, w: Int, h: Int, radius: Int) {
    val div = radius * 2 + 1
    for (x in 0 until w) {
        var rSum = 0
        var gSum = 0
        var bSum = 0
        for (i in -radius..radius) {
            val px = src[i.coerceIn(0, h - 1) * w + x]
            rSum += (px shr 16) and 0xFF
            gSum += (px shr 8) and 0xFF
            bSum += px and 0xFF
        }
        for (y in 0 until h) {
            dst[y * w + x] = (0xFF shl 24) or ((rSum / div) shl 16) or ((gSum / div) shl 8) or (bSum / div)
            val addPx = src[(y + radius + 1).coerceIn(0, h - 1) * w + x]
            val subPx = src[(y - radius).coerceIn(0, h - 1) * w + x]
            rSum += ((addPx shr 16) and 0xFF) - ((subPx shr 16) and 0xFF)
            gSum += ((addPx shr 8) and 0xFF) - ((subPx shr 8) and 0xFF)
            bSum += (addPx and 0xFF) - (subPx and 0xFF)
        }
    }
}

private const val BUF_W = 24
private const val BUF_H = 48
private const val ART_SIZE = 48
private const val FRAME_INTERVAL_MS = 50L // 20 fps
private const val CROSSFADE_DURATION_MS = 1000f

private const val AURORA_AGSL = """
uniform float2 iResolution;
uniform float iTime;
uniform float3 iColorA;
uniform float3 iColorB;
half4 main(float2 fragCoord) {
    float2 uv = fragCoord / iResolution;
    float wave1 = 0.5 + 0.5 * sin(uv.x * 3.4 + uv.y * 2.1 + iTime * 0.65);
    float wave2 = 0.5 + 0.5 * cos(uv.y * 4.0 - uv.x * 2.4 - iTime * 0.48);
    float band = smoothstep(0.25, 0.95, wave1 * 0.65 + wave2 * 0.35);
    float lobe = smoothstep(0.15, 0.9, wave2);
    float3 col = mix(iColorA, iColorB, lobe);
    return half4(half3(col * band), half(band));
}
"""
