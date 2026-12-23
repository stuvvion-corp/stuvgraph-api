package org.stuvvion.stuvgraph.media.adapter.output.vips

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import org.slf4j.LoggerFactory
import org.stuvvion.stuvgraph.media.application.ImageTransformer
import org.stuvvion.stuvgraph.media.domain.ImageFormat
import org.stuvvion.stuvgraph.media.domain.ImageVariant

/**
 * libvips (`vipsthumbnail`, paquete `libvips-tools` de la imagen Docker). Va en un proceso aparte: un archivo dañado no tumba la API
 * y la memoria se devuelve al terminar. Los argumentos se pasan como lista (sin shell) y las rutas son temporales propias.
 */
class VipsImageTransformer(private val command: String = "vipsthumbnail", private val headerCommand: String = "vipsheader", private val timeoutSeconds: Long = 20) : ImageTransformer {
    private val log = LoggerFactory.getLogger(javaClass)

    /** Se comprueba una vez, al arrancar. */
    override val available: Boolean = runCatching {
        val p = ProcessBuilder(command, "--vips-version").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
        p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0
    }.getOrDefault(false)

    init { if (!available) log.warn("{} not found: images are delivered without transformation", command) }

    override suspend fun transform(source: Path, target: Path, variant: ImageVariant) = runInterruptible(Dispatchers.IO) {
        checkDimensions(source)
        val process = ProcessBuilder(arguments(source, target, variant)).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .apply { environment()["VIPS_CONCURRENCY"] = "1"; environment()["VIPS_BLOCK_UNTRUSTED"] = "1" }.start()
        try {
            check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) { "image transformation timed out" }
            check(process.exitValue() == 0 && Files.exists(target)) { "image transformation failed (${process.exitValue()})" }
        } finally {
            process.destroyForcibly()
        }
    }

    /** Un archivo pequeño puede declarar dimensiones enormes y agotar la memoria al abrirlo. */
    private fun checkDimensions(source: Path) {
        val p = ProcessBuilder(headerCommand, source.toString()).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            check(p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0) { "image cannot be read" }
            val (w, h) = DIMENSIONS.find(p.inputReader().readText().substringAfterLast(": "))?.destructured ?: error("image cannot be read")
            check(w.toLong() * h.toLong() <= MAX_PIXELS) { "image has too many pixels (${w}x$h)" }
        } finally {
            p.destroyForcibly()
        }
    }

    private fun arguments(source: Path, target: Path, v: ImageVariant): List<String> {
        // `>` = nunca ampliar. Con proporción fija se recorta la zona con más contenido.
        val size = v.height?.let { listOf("--size", "${v.width}x$it", "--smartcrop", "attention") } ?: listOf("--size", "${v.width}x>")
        val save = when (v.format) {
            ImageFormat.JPEG -> "[Q=${v.quality},strip,optimize_coding,interlace,background=255]"
            ImageFormat.WEBP -> "[Q=${v.quality},strip,effort=4]"
            ImageFormat.PNG -> "[strip,compression=8]"
        }
        return listOf(command, source.toString()) + size + listOf("--export-profile", "srgb", "--output", target.toString() + save)
    }

    private companion object {
        const val MAX_PIXELS = 50_000_000L
        val DIMENSIONS = Regex("^(\\d+)x(\\d+)")
    }
}
