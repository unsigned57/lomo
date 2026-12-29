package com.lomo.app.feature.gallery

import android.graphics.Bitmap
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt

private const val THUMBHASH_BITMAP_CACHE_LIMIT = 256
private const val THUMBHASH_MIN_HEADER_BYTES = 5
private const val THUMBHASH_ALPHA_HEADER_BYTES = 6
private const val THUMBHASH_MAX_BYTES = 25
private const val THUMBHASH_MAX_EDGE = 32.0

private const val COLOR_FREQUENCIES = 3
private const val ALPHA_FREQUENCIES = 5
private const val MAX_FREQUENCIES = 7
private const val CHROMA_SCALE = 1.25f
private const val COEFFICIENT_CENTER = 7.5f
private const val ALPHA_SHIFT = 24
private const val RED_SHIFT = 16
private const val GREEN_SHIFT = 8

private class ThumbHashCacheKey(private val bytes: ByteArray) {
    private val cachedHash: Int = bytes.contentHashCode()

    override fun equals(other: Any?): Boolean = other is ThumbHashCacheKey && bytes.contentEquals(other.bytes)

    override fun hashCode(): Int = cachedHash
}

private val thumbHashBitmaps = LruCache<ThumbHashCacheKey, ImageBitmap>(THUMBHASH_BITMAP_CACHE_LIMIT)

internal fun clearThumbHashCache() {
    thumbHashBitmaps.evictAll()
}

internal fun peekThumbHashBitmap(hash: ByteArray): ImageBitmap? {
    if (hash.size !in THUMBHASH_MIN_HEADER_BYTES..THUMBHASH_MAX_BYTES) return null
    return thumbHashBitmaps[ThumbHashCacheKey(hash)]
}

internal fun decodeThumbHashBitmap(hash: ByteArray): ImageBitmap? {
    if (hash.size !in THUMBHASH_MIN_HEADER_BYTES..THUMBHASH_MAX_BYTES) return null
    val cacheKey = ThumbHashCacheKey(hash.copyOf())
    thumbHashBitmaps[cacheKey]?.let { return it }
    val decoded = decodeThumbHashRgba(hash) ?: return null
    val bitmap = Bitmap.createBitmap(decoded.argb, decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
        .asImageBitmap()
    thumbHashBitmaps.put(cacheKey, bitmap)
    return bitmap
}

internal class DecodedThumbHash(val width: Int, val height: Int, val argb: IntArray)

private class ThumbHashChannel(val dc: Float, val ac: FloatArray, val nx: Int, val ny: Int)

private class ThumbHashCoefficients(private val hash: ByteArray, private val start: Int) {
    private var index = 0

    fun read(nx: Int, ny: Int, dc: Float, scale: Float): ThumbHashChannel? {
        val ac = FloatArray(nx * ny)
        var out = 0
        for (cy in 0 until ny) {
            var cx = if (cy > 0) 0 else 1
            while (cx * ny < nx * (ny - cy)) {
                val sample = hash.getOrNull(start + (index shr 1))?.toInt() ?: return null
                val nibble = (sample shr ((index and 1) shl 2)) and 15
                ac[out++] = (nibble / COEFFICIENT_CENTER - 1.0f) * scale
                index++
                cx++
            }
        }
        return ThumbHashChannel(dc, ac, nx, ny)
    }
}

internal fun decodeThumbHashRgba(hash: ByteArray): DecodedThumbHash? {
    if (hash.size < THUMBHASH_MIN_HEADER_BYTES) return null
    val header24 = (hash[0].toInt() and 0xFF) or
        ((hash[1].toInt() and 0xFF) shl 8) or
        ((hash[2].toInt() and 0xFF) shl 16)
    val header16 = (hash[3].toInt() and 0xFF) or ((hash[4].toInt() and 0xFF) shl 8)
    val hasAlpha = (header24 shr 23) != 0
    val headerSize = if (hasAlpha) THUMBHASH_ALPHA_HEADER_BYTES else THUMBHASH_MIN_HEADER_BYTES
    if (hash.size < headerSize) return null

    val longEdge = if (hasAlpha) ALPHA_FREQUENCIES else MAX_FREQUENCIES
    val shortEdge = header16 and 7
    val isLandscape = (header16 shr 15) != 0
    val lx = if (isLandscape) longEdge else shortEdge
    val ly = if (isLandscape) shortEdge else longEdge
    if (shortEdge == 0) return null

    val coefficients = ThumbHashCoefficients(hash, headerSize)
    val l = coefficients.read(
        max(COLOR_FREQUENCIES, lx),
        max(COLOR_FREQUENCIES, ly),
        (header24 and 63) / 63.0f,
        ((header24 shr 18) and 31) / 31.0f,
    )
    val p = coefficients.read(
        COLOR_FREQUENCIES,
        COLOR_FREQUENCIES,
        ((header24 shr 6) and 63) / 31.5f - 1.0f,
        ((header16 shr 3) and 63) / 63.0f * CHROMA_SCALE,
    )
    val q = coefficients.read(
        COLOR_FREQUENCIES,
        COLOR_FREQUENCIES,
        ((header24 shr 12) and 63) / 31.5f - 1.0f,
        ((header16 shr 9) and 63) / 63.0f * CHROMA_SCALE,
    )
    val alpha = if (hasAlpha) {
        val header = hash[THUMBHASH_MIN_HEADER_BYTES].toInt()
        coefficients.read(
            ALPHA_FREQUENCIES,
            ALPHA_FREQUENCIES,
            (header and 15) / 15.0f,
            ((header shr 4) and 15) / 15.0f,
        )
    } else {
        null
    }
    val alphaAvailable = !hasAlpha || alpha != null
    return if (l != null && p != null && q != null && alphaAvailable) {
        renderThumbHash(l, p, q, alpha, lx.toFloat() / ly)
    } else {
        null
    }
}

private fun renderThumbHash(
    luminance: ThumbHashChannel,
    yellowBlue: ThumbHashChannel,
    redGreen: ThumbHashChannel,
    alpha: ThumbHashChannel?,
    ratio: Float,
): DecodedThumbHash {
    val w = (if (ratio > 1.0f) THUMBHASH_MAX_EDGE else THUMBHASH_MAX_EDGE * ratio).roundToInt().coerceAtLeast(1)
    val h = (if (ratio > 1.0f) THUMBHASH_MAX_EDGE / ratio else THUMBHASH_MAX_EDGE).roundToInt().coerceAtLeast(1)
    val argb = IntArray(w * h)
    val fx = FloatArray(MAX_FREQUENCIES)
    val fy = FloatArray(MAX_FREQUENCIES)

    for (y in 0 until h) {
        val py = (y + 0.5f) / h
        for (cy in 0 until max(luminance.ny, ALPHA_FREQUENCIES)) {
            fy[cy] = cos(PI * py * cy).toFloat()
        }
        for (x in 0 until w) {
            val px = (x + 0.5f) / w
            for (cx in 0 until max(luminance.nx, ALPHA_FREQUENCIES)) {
                fx[cx] = cos(PI * px * cx).toFloat()
            }
            val l = evalChannel(luminance, fx, fy)
            val p = evalChannel(yellowBlue, fx, fy)
            val q = evalChannel(redGreen, fx, fy)
            val a = alpha?.let { evalChannel(it, fx, fy) } ?: 1.0f
            val b = l - (2.0f / 3.0f) * p
            val r = (3.0f * l - b + q) * 0.5f
            val g = r - q
            argb[y * w + x] = packArgb(r, g, b, a)
        }
    }
    return DecodedThumbHash(w, h, argb)
}

private fun evalChannel(channel: ThumbHashChannel, fx: FloatArray, fy: FloatArray): Float {
    val nx = channel.nx
    val ny = channel.ny
    var acc = channel.dc
    var idx = 0
    for (cy in 0 until ny) {
        val fy2 = fy[cy] * 2.0f
        var cx = if (cy > 0) 0 else 1
        while (cx * ny < nx * (ny - cy)) {
            acc += channel.ac[idx++] * fx[cx] * fy2
            cx++
        }
    }
    return acc
}

private fun packArgb(r: Float, g: Float, b: Float, a: Float): Int {
    val ai = (a.coerceIn(0.0f, 1.0f) * 255.0f).roundToInt()
    val ri = (r.coerceIn(0.0f, 1.0f) * 255.0f).roundToInt()
    val gi = (g.coerceIn(0.0f, 1.0f) * 255.0f).roundToInt()
    val bi = (b.coerceIn(0.0f, 1.0f) * 255.0f).roundToInt()
    return (ai shl ALPHA_SHIFT) or (ri shl RED_SHIFT) or (gi shl GREEN_SHIFT) or bi
}
