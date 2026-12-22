package org.stuvvion.stuvgraph.media.domain

import java.time.Instant
import java.util.UUID
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException

enum class AssetStatus { PENDING, READY }

data class Asset(
    val id: UUID,
    val projectId: UUID,
    val status: AssetStatus,
    val fileName: String,
    val mimeType: String,
    val size: Long,
    val storageKey: String,
    val folder: String,
    val title: String?,
    val alt: Map<String, String>,
    val createdBy: String,
    val createdAt: Instant,
    val updatedAt: Instant,
)

/** Reglas de archivos: tipos permitidos (sin HTML ni ejecutables), tamaño máximo, nombres y carpetas saneados. */
object MediaPolicy {
    val ALLOWED_TYPES: Set<String> = setOf(
        "image/jpeg", "image/png", "image/gif", "image/webp", "image/avif", "image/svg+xml",
        "application/pdf", "text/plain", "text/csv", "application/json",
        "video/mp4", "video/webm", "audio/mpeg", "audio/ogg", "audio/wav",
    )

    /** SVG puede llevar scripts: se entrega como descarga, nunca para mostrarse inline. */
    fun inline(mimeType: String) = mimeType != "image/svg+xml"

    fun checkType(mimeType: String): String {
        val m = mimeType.substringBefore(';').trim().lowercase()
        if (m !in ALLOWED_TYPES) throw InvalidInputException("file type not allowed", mapOf("mimeType" to "allowed: ${ALLOWED_TYPES.joinToString()}"))
        return m
    }

    fun checkSize(size: Long, maxBytes: Long) {
        if (size <= 0) throw InvalidInputException("empty file", mapOf("size" to "must be > 0"))
        if (size > maxBytes) throw InvalidInputException("file too large", mapOf("size" to "max $maxBytes bytes"))
    }

    /** Nombre seguro para la clave de S3 y la cabecera Content-Disposition: sin rutas, sin caracteres de control. */
    fun fileName(raw: String): String {
        val base = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val clean = base.replace(Regex("[^A-Za-z0-9._ -]"), "_").replace(Regex("\\s+"), "-").trim('.', '-', '_')
        if (clean.isEmpty()) throw InvalidInputException("invalid file name", mapOf("fileName" to "invalid"))
        return clean.take(150)
    }

    /** `logo.png` o una conversión suya (`conversions/logo-large.webp`), como las escribía el PHP. */
    fun matchesLegacyPath(fileName: String, path: String): Boolean {
        val asked = runCatching { fileName(path) }.getOrNull() ?: return false
        if (asked == fileName) return true
        return "/conversions/" in "/${path.trimStart('/')}" && asked.startsWith(fileName.substringBeforeLast('.') + "-")
    }

    fun folder(raw: String?): String {
        if (raw.isNullOrBlank()) return "/"
        val parts = raw.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.any { it == "." || it == ".." || !it.matches(Regex("[\\p{L}\\p{N} _.-]{1,60}")) }) throw InvalidInputException("invalid folder", mapOf("folder" to "invalid"))
        if (parts.size > 8) throw InvalidInputException("folder too deep", mapOf("folder" to "max 8 levels"))
        return "/" + parts.joinToString("/")
    }

    fun storageKey(projectId: UUID, assetId: UUID, fileName: String) = "projects/$projectId/$assetId/$fileName"
}
