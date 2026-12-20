package com.yvesds.vt5.core.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.RenderEffect
import android.graphics.Shader
import android.util.AttributeSet
import android.util.Log
import android.util.LruCache
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.annotation.DrawableRes
import androidx.core.content.withStyledAttributes
import com.yvesds.vt5.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Schermvullende achtergrond-View voor telefoon en tablet zonder vervorming of afsnijden:
 * - Achtergrondlaag: dezelfde afbeelding via CENTER_CROP + hardware-versnelde RenderEffect blur
 *   (API 33+) en subtiele dim-overlay, zodat er nooit zwarte zij- of boven/onderbalken zijn.
 * - Voorgrondlaag: dezelfde Bitmap-instantie via FIT_CENTER, zodat tekst (zoals 'VoiceTally')
 *   en de volledige compositie op elke beeldverhouding (21:9 tot 4:3) 100% binnen beeld blijven.
 *
 * Geheugen & performance:
 * - Decodeert één gedeelde Bitmap asynchroon op Dispatchers.IO via ImageDecoder met
 *   MEMORY_POLICY_LOW_RAM en gecapte doelresolutie (<< 15 MB, typisch 1 tot 4 MB).
 * - Hergebruikt gedecodeerde Bitmaps via een compacte LruCache over schermen heen.
 */
class AdaptiveBackdropView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val blurredBackdropView: ImageView
    private val backdropDimView: View
    private val foregroundView: ImageView

    @DrawableRes
    private var drawableResId: Int = 0
    private var blurRadiusPx: Float = DEFAULT_BLUR_RADIUS_DP * resources.displayMetrics.density
    private var dimAlpha: Float = DEFAULT_DIM_ALPHA
    private var maxEdgePx: Int = DEFAULT_MAX_EDGE_PX

    private var viewScope: CoroutineScope? = null
    private var decodeJob: Job? = null
    private var lastLoadedKey: CacheKey? = null

    init {
        val defaultBlurPx = DEFAULT_BLUR_RADIUS_DP * resources.displayMetrics.density
        context.withStyledAttributes(attrs, R.styleable.AdaptiveBackdropView, defStyleAttr, 0) {
            drawableResId = getResourceId(R.styleable.AdaptiveBackdropView_backdropSrc, 0)
            blurRadiusPx = getDimension(
                R.styleable.AdaptiveBackdropView_backdropBlurRadius,
                defaultBlurPx
            )
            dimAlpha = getFloat(
                R.styleable.AdaptiveBackdropView_backdropDimAlpha,
                DEFAULT_DIM_ALPHA
            ).coerceIn(0f, 1f)
            maxEdgePx = getInt(
                R.styleable.AdaptiveBackdropView_backdropMaxEdgePx,
                DEFAULT_MAX_EDGE_PX
            ).coerceIn(256, 2048)
        }

        val matchParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

        blurredBackdropView = ImageView(context).apply {
            layoutParams = LayoutParams(matchParams)
            scaleType = ImageView.ScaleType.CENTER_CROP
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            if (!isInEditMode && blurRadiusPx > 0f) {
                setRenderEffect(
                    RenderEffect.createBlurEffect(
                        blurRadiusPx,
                        blurRadiusPx,
                        Shader.TileMode.CLAMP
                    )
                )
            }
        }

        backdropDimView = View(context).apply {
            layoutParams = LayoutParams(matchParams)
            setBackgroundColor(Color.BLACK)
            alpha = dimAlpha
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        foregroundView = ImageView(context).apply {
            layoutParams = LayoutParams(matchParams)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        addView(blurredBackdropView)
        addView(backdropDimView)
        addView(foregroundView)

        if (isInEditMode && drawableResId != 0) {
            blurredBackdropView.setImageResource(drawableResId)
            foregroundView.setImageResource(drawableResId)
        }
    }

    /** Programmatisch een ander drawable-resource instellen (bijv. vanuit code). */
    @Suppress("unused")
    fun setBackdropResource(@DrawableRes resId: Int) {
        if (drawableResId == resId && lastLoadedKey != null) return
        drawableResId = resId
        lastLoadedKey = null
        if (isInEditMode) {
            if (resId != 0) {
                blurredBackdropView.setImageResource(resId)
                foregroundView.setImageResource(resId)
            }
            return
        }
        if (width > 0 && height > 0) {
            loadForCurrentBounds(width, height)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (isInEditMode) return
        if (viewScope == null) {
            viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
        if (width > 0 && height > 0) {
            loadForCurrentBounds(width, height)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (isInEditMode) return
        if (w > 0 && h > 0) {
            loadForCurrentBounds(w, h)
        }
    }

    override fun onDetachedFromWindow() {
        decodeJob?.cancel()
        decodeJob = null
        viewScope?.cancel()
        viewScope = null
        super.onDetachedFromWindow()
    }

    private fun loadForCurrentBounds(viewWidth: Int, viewHeight: Int) {
        val resId = drawableResId
        if (resId == 0) return

        // Cap de maximale afmeting per as zodat de gedecodeerde bitmap altijd ruim onder 15 MB blijft
        val reqW = min(viewWidth, maxEdgePx)
        val reqH = min(viewHeight, maxEdgePx)
        // Kwantisering op 64px voorkomt onnodige her-decodering bij kleine inset/hoogte-wijzigingen
        val bucketW = ((reqW + 63) / 64) * 64
        val bucketH = ((reqH + 63) / 64) * 64
        val key = CacheKey(resId, bucketW, bucketH)

        if (key == lastLoadedKey && foregroundView.drawable != null) return

        val cached = bitmapCache.get(key)
        if (cached != null && !cached.isRecycled) {
            applyBitmap(cached, key)
            return
        }

        val scope = viewScope ?: return
        decodeJob?.cancel()
        val appResources = context.applicationContext.resources
        decodeJob = scope.launch {
            val decoded = withContext(Dispatchers.IO) {
                decodeScaledBitmap(appResources, resId, bucketW, bucketH)
            }
            if (decoded != null) {
                bitmapCache.put(key, decoded)
                applyBitmap(decoded, key)
            }
        }
    }

    private fun applyBitmap(bitmap: Bitmap, key: CacheKey) {
        lastLoadedKey = key
        blurredBackdropView.setImageBitmap(bitmap)
        foregroundView.setImageBitmap(bitmap)
    }

    private data class CacheKey(
        @param:DrawableRes val resId: Int,
        val maxWidth: Int,
        val maxHeight: Int
    )

    companion object {
        private const val TAG = "AdaptiveBackdropView"
        private const val DEFAULT_BLUR_RADIUS_DP = 24f
        private const val DEFAULT_DIM_ALPHA = 0.28f
        private const val DEFAULT_MAX_EDGE_PX = 1920
        private const val MAX_CACHE_BYTES = 12 * 1024 * 1024 // 12 MB plafond voor gedeelde achtergronden

        private val bitmapCache = object : LruCache<CacheKey, Bitmap>(MAX_CACHE_BYTES) {
            override fun sizeOf(key: CacheKey, value: Bitmap): Int {
                return value.allocationByteCount.coerceAtLeast(1)
            }
        }

        fun clearCache() {
            bitmapCache.evictAll()
        }

        private fun decodeScaledBitmap(
            resources: android.content.res.Resources,
            @DrawableRes resId: Int,
            maxW: Int,
            maxH: Int
        ): Bitmap? {
            return try {
                val source = ImageDecoder.createSource(resources, resId)
                ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                    val srcW = info.size.width.coerceAtLeast(1)
                    val srcH = info.size.height.coerceAtLeast(1)
                    // Nooit opschalen voorbij de oorspronkelijke bronresolutie;
                    // alleen terugschalen wanneer bron groter is dan beschikbare viewport/cap.
                    val scale = min(
                        1f,
                        min(maxW.toFloat() / srcW.toFloat(), maxH.toFloat() / srcH.toFloat())
                    )
                    val targetW = (srcW * scale).roundToInt().coerceAtLeast(1)
                    val targetH = (srcH * scale).roundToInt().coerceAtLeast(1)
                    decoder.setTargetSize(targetW, targetH)
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.memorySizePolicy = ImageDecoder.MEMORY_POLICY_LOW_RAM
                }
            } catch (e: Exception) {
                Log.w(TAG, "Kon achtergrond-drawable ($resId) niet decoderen: ${e.message}", e)
                null
            }
        }
    }
}
