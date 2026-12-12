package org.stuvvion.stuvgraph.importer.adapter.output.files

import java.nio.file.Files
import java.nio.file.Path
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.stuvvion.stuvgraph.importer.application.LegacyFiles
import org.stuvvion.stuvgraph.importer.domain.LegacyMedia

/**
 * Archivos del disco `public` de spatie/medialibrary (ruta por defecto `{root}/public/{media.id}/{file_name}`).
 * `root` es el `storage/app` del CMS montado en solo lectura. Nunca sale de `root`.
 */
class LocalLegacyFiles(root: String) : LegacyFiles {
    private val base: Path = Path.of(root).toAbsolutePath().normalize()

    override suspend fun read(media: LegacyMedia): ByteArray? = withContext(Dispatchers.IO) {
        val p = base.resolve("public").resolve(media.id.toString()).resolve(media.fileName).normalize()
        if (!p.startsWith(base) || !Files.isRegularFile(p)) null else Files.readAllBytes(p)
    }
}
