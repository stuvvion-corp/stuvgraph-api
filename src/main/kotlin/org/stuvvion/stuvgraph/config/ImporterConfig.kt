package org.stuvvion.stuvgraph.config

import java.time.Clock
import java.util.UUID
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.importer.adapter.input.cli.ImportRunner
import org.stuvvion.stuvgraph.importer.adapter.output.files.LocalLegacyFiles
import org.stuvvion.stuvgraph.importer.adapter.output.legacy.JdbcLegacySource
import org.stuvvion.stuvgraph.importer.adapter.output.persistence.R2dbcImportSink
import org.stuvvion.stuvgraph.importer.application.ImportOptions
import org.stuvvion.stuvgraph.importer.application.LegacyImporter
import org.stuvvion.stuvgraph.importer.application.MediaUploader
import org.stuvvion.stuvgraph.media.application.MediaStorage
import org.stuvvion.stuvgraph.shared.domain.SecretCipher

/** Importador del CMS Laravel. Solo se crea con `stuvgraph.import.enabled=true` (contenedor de un solo uso). */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty("stuvgraph.import.enabled", havingValue = "true")
class ImporterConfig {

    @Bean fun legacyImporter(
        db: DatabaseClient, storage: MediaStorage, cipher: SecretCipher, clock: Clock,
        @Value("\${stuvgraph.import.legacy.url}") url: String,
        @Value("\${stuvgraph.import.legacy.user}") user: String,
        @Value("\${stuvgraph.import.legacy.password}") password: String,
        @Value("\${stuvgraph.import.files-root:/legacy-storage}") filesRoot: String,
    ) = LegacyImporter(JdbcLegacySource(url, user, password), R2dbcImportSink(db), LocalLegacyFiles(filesRoot), uploader(storage), cipher, clock)

    @Bean fun importRunner(
        importer: LegacyImporter, context: ConfigurableApplicationContext,
        @Value("\${stuvgraph.import.dry-run:false}") dryRun: Boolean,
        @Value("\${stuvgraph.import.include-media:true}") includeMedia: Boolean,
        @Value("\${stuvgraph.import.default-organization-id:}") defaultOrg: String,
        @Value("\${stuvgraph.import.team-ids:}") teamIds: String,
        @Value("\${stuvgraph.import.only-missing:false}") onlyMissing: Boolean,
        @Value("\${stuvgraph.import.report-file:}") reportFile: String,
    ) = ImportRunner(
        importer,
        ImportOptions(dryRun, defaultOrg.takeIf { it.isNotBlank() }?.let(UUID::fromString), includeMedia,
            teamIds.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet(), onlyMissing),
        reportFile, context,
    )

    companion object {
        fun uploader(storage: MediaStorage) = object : MediaUploader {
            override val configured get() = storage.configured
            override suspend fun put(key: String, bytes: ByteArray, contentType: String) = storage.put(key, bytes, contentType)
        }
    }
}
