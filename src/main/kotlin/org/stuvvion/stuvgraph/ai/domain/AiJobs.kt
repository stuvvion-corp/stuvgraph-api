package org.stuvvion.stuvgraph.ai.domain

import java.time.Instant
import java.util.UUID

enum class JobKind { TRANSLATE, SEO }
enum class ItemStatus { PENDING, READY, APPLIED, DISCARDED, FAILED }

/** Lo que la IA propone para una entrada: valores de un idioma, o metadatos SEO. */
data class Proposal(val values: Map<String, Any?>? = null, val seo: Map<String, Any?>? = null)

data class AiJob(
    val id: UUID, val projectId: UUID, val kind: JobKind, val contentType: String, val locale: String, val paused: String?,
    val createdBy: String, val createdAt: Instant, val counts: Map<ItemStatus, Int>,
) {
    val total: Int get() = counts.values.sum()
    fun count(s: ItemStatus) = counts[s] ?: 0
    val running: Boolean get() = paused == null && count(ItemStatus.PENDING) > 0
}

data class AiJobItem(val jobId: UUID, val entryId: UUID, val status: ItemStatus, val version: Int?, val proposal: Proposal?, val error: String?, val attempts: Int)
