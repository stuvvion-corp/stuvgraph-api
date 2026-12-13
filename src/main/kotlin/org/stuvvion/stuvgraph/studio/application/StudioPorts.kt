package org.stuvvion.stuvgraph.studio.application

import java.time.Instant
import java.util.UUID

data class StoredSettings(val data: Map<String, Any?>, val secretsEnc: String?, val updatedAt: Instant?)

interface SettingsRepository {
    suspend fun all(projectId: UUID): Map<String, StoredSettings>
    suspend fun find(projectId: UUID, section: String): StoredSettings?
    suspend fun save(projectId: UUID, section: String, data: Map<String, Any?>, secretsEnc: String?, actor: String)
}

data class SeoCheck(val id: UUID, val url: String, val status: String, val score: Int?, val result: Map<String, Any?>, val error: String?, val createdBy: String?, val createdAt: Instant)

interface SeoCheckRepository {
    suspend fun insert(projectId: UUID, url: String, status: String, score: Int?, result: Map<String, Any?>, error: String?, actor: String): SeoCheck
    suspend fun list(projectId: UUID, limit: Int): List<SeoCheck>
    suspend fun find(projectId: UUID, id: UUID): SeoCheck?
    suspend fun countToday(projectId: UUID): Int
}

data class Insight(
    val id: UUID, val kind: String, val severity: String, val title: String, val description: String,
    val entryId: UUID?, val contentType: String?, val data: Map<String, Any?>, val createdAt: Instant,
)
data class NewInsight(val kind: String, val severity: String, val title: String, val description: String, val entryId: UUID?, val contentType: String?, val data: Map<String, Any?>)

interface InsightRepository {
    suspend fun replaceAll(projectId: UUID, items: List<NewInsight>)
    suspend fun list(projectId: UUID): List<Insight>
}

data class BackupInfo(val id: UUID, val fileName: String, val sizeBytes: Long, val entries: Int, val types: Int, val createdBy: String?, val createdAt: Instant)

interface BackupRepository {
    suspend fun insert(projectId: UUID, fileName: String, payload: ByteArray, entries: Int, types: Int, actor: String): BackupInfo
    suspend fun list(projectId: UUID): List<BackupInfo>
    suspend fun payload(projectId: UUID, id: UUID): Pair<BackupInfo, ByteArray>?
    suspend fun delete(projectId: UUID, id: UUID): Boolean
    suspend fun prune(projectId: UUID, keep: Int)
}

/** Serializa (JSON comprimido) los datos de una copia y los ajustes secretos. */
interface StudioCodec {
    fun pack(value: Any?): ByteArray
    fun writeJson(value: Map<String, String>): String
    fun readJson(text: String): Map<String, String>
}

/** Descarga de páginas públicas para la auditoría SEO (solo destinos públicos, tamaño y tiempo limitados). */
interface PageFetcher {
    suspend fun fetch(url: String): FetchedPage
}
data class FetchedPage(val status: Int, val html: String, val finalUrl: String, val millis: Long, val headers: Map<String, String> = emptyMap(), val redirects: Int = 0)
