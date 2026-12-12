package org.stuvvion.stuvgraph.importer.adapter.input.cli

import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.stuvvion.stuvgraph.importer.application.ImportOptions
import org.stuvvion.stuvgraph.importer.application.LegacyImporter
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec

/**
 * Modo importación: `STUVGRAPH_IMPORT_ENABLED=true` en un contenedor de un solo uso (`docker compose run --rm`).
 * Ejecuta la importación, imprime el informe en JSON y termina: código 0 si los conteos cuadran, 3 si hay diferencias, 1 si falla.
 */
class ImportRunner(
    private val importer: LegacyImporter,
    private val options: ImportOptions,
    private val reportFile: String,
    private val context: ConfigurableApplicationContext,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        val code = try {
            val report = runBlocking { importer.run(options) }
            val json = JsonCodec.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(report)
            println("==== INFORME DE IMPORTACIÓN ====\n$json")
            if (reportFile.isNotBlank()) Files.writeString(Path.of(reportFile), json)
            if (report.ok) 0 else 3
        } catch (e: Exception) {
            log.error("La importación falló", e); 1
        }
        exitProcess(SpringApplication.exit(context, { code }))
    }
}
