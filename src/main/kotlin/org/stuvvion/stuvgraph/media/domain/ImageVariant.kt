package org.stuvvion.stuvgraph.media.domain

import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

enum class ImageFormat(val mimeType: String, val extension: String) {
    JPEG("image/jpeg", "jpg"), PNG("image/png", "png"), WEBP("image/webp", "webp");

    companion object {
        fun ofMime(mimeType: String) = entries.firstOrNull { it.mimeType == mimeType }
        fun parse(raw: String) = when (raw.lowercase()) {
            "jpg", "jpeg" -> JPEG
            "png" -> PNG
            "webp" -> WEBP
            else -> throw InvalidInputException("unknown image format", mapOf("fm" to "auto, webp, jpg or png"))
        }
    }
}

/**
 * Versión de una imagen pedida por URL (`?w=828&fm=webp&q=75&ar=16:9`). El ancho y la calidad se ajustan a valores fijos:
 * así cada imagen tiene un número limitado de versiones y nadie puede llenar el disco pidiendo tamaños al azar.
 */
data class ImageVariant(val width: Int, val ratio: Ratio?, val format: ImageFormat, val quality: Int) {
    /** Alto exacto cuando se pide recorte; sin proporción, la imagen conserva la suya. */
    val height: Int? get() = ratio?.let { Math.round(width.toDouble() * it.h / it.w).toInt() }

    val name: String get() = "w$width" + (ratio?.let { "-${it.name.lowercase()}" } ?: "") + "-q$quality.${format.extension}"

    enum class Ratio(val text: String, val w: Double, val h: Double) {
        SQUARE("1:1", 1.0, 1.0), CLASSIC("4:3", 4.0, 3.0), PHOTO("3:2", 3.0, 2.0), WIDE("16:9", 16.0, 9.0), SOCIAL("1.91:1", 1.91, 1.0),
        PORTRAIT("3:4", 3.0, 4.0), TALL("2:3", 2.0, 3.0), STORY("9:16", 9.0, 16.0),
    }

    companion object {
        val WIDTHS = listOf(64, 128, 256, 384, 640, 828, 1080, 1200, 1920, 2560)
        val QUALITIES = listOf(50, 65, 75, 85)
        val SOURCES = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/avif")
        private const val DEFAULT_QUALITY = 75

        /** Null = no se pidió transformar o el archivo no es una imagen que se pueda transformar: se sirve el original. */
        fun of(mimeType: String, width: Int?, ratio: String?, format: String?, quality: Int?, acceptsWebp: Boolean): ImageVariant? {
            if (width == null && ratio == null && format == null && quality == null) return null
            val r = ratio?.let { raw -> Ratio.entries.firstOrNull { it.text == raw } ?: throw InvalidInputException("unknown ratio", mapOf("ar" to Ratio.entries.joinToString { it.text })) }
            if (width != null && width < 1) throw InvalidInputException("invalid width", mapOf("w" to "must be > 0"))
            if (quality != null && quality !in 1..100) throw InvalidInputException("invalid quality", mapOf("q" to "1 to 100"))
            // GIF y AVIF no se vuelven a escribir en su formato: pasan a WebP.
            val same = ImageFormat.ofMime(mimeType) ?: ImageFormat.WEBP
            val f = when {
                format == null -> same
                format.equals("auto", ignoreCase = true) -> if (acceptsWebp) ImageFormat.WEBP else same.takeIf { it != ImageFormat.WEBP } ?: ImageFormat.JPEG
                else -> ImageFormat.parse(format)
            }
            if (mimeType !in SOURCES) return null
            val w = width ?: 1920
            val q = quality ?: DEFAULT_QUALITY
            return ImageVariant(WIDTHS.firstOrNull { it >= w } ?: WIDTHS.last(), r, f, QUALITIES.minBy { Math.abs(it - q) })
        }

        fun prefix(asset: Asset) = asset.storageKey.substringBeforeLast('/') + "/variants/"
        fun key(asset: Asset, v: ImageVariant) = prefix(asset) + v.name
    }
}
