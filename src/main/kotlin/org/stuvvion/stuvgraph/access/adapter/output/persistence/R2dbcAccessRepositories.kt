package org.stuvvion.stuvgraph.access.adapter.output.persistence

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.r2dbc.core.awaitRowsUpdated
import org.stuvvion.stuvgraph.access.application.ApiKeyRepository
import org.stuvvion.stuvgraph.access.application.ProjectRef
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.access.domain.ApiKey

class R2dbcApiKeyRepository(private val db: DatabaseClient) : ApiKeyRepository {
    override suspend fun findByHash(tokenHash: String): ApiKey? =
        db.sql(
            """SELECT k.id, k.project_id, p.organization_id, k.environment, k.abilities, k.expires_at, k.revoked_at
               FROM api_keys k JOIN projects p ON p.id = k.project_id WHERE k.token_hash = :h""",
        ).bind("h", tokenHash).map { row, _ ->
            ApiKey(
                id = row.get("id", UUID::class.java)!!,
                projectId = row.get("project_id", UUID::class.java)!!,
                organizationId = row.get("organization_id", UUID::class.java)!!,
                environment = row.get("environment", String::class.java)!!,
                abilities = (row.get("abilities", Array<String>::class.java) ?: emptyArray()).toSet(),
                expiresAt = row.get("expires_at", OffsetDateTime::class.java)?.toInstant(),
                revokedAt = row.get("revoked_at", OffsetDateTime::class.java)?.toInstant(),
            )
        }.one().awaitSingleOrNull()

    override suspend fun touch(id: UUID, at: Instant) {
        db.sql("UPDATE api_keys SET last_used_at = :at WHERE id = :id AND (last_used_at IS NULL OR last_used_at < :at - interval '1 minute')")
            .bind("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC)).bind("id", id).fetch().awaitRowsUpdated()
    }
}

class R2dbcProjectRepository(private val db: DatabaseClient) : ProjectRepository {
    private val select = "SELECT id, organization_id, default_locale, locales FROM projects"

    private fun map(row: io.r2dbc.spi.Row) = ProjectRef(
        id = row.get("id", UUID::class.java)!!,
        organizationId = row.get("organization_id", UUID::class.java)!!,
        defaultLocale = row.get("default_locale", String::class.java)!!,
        locales = (row.get("locales", Array<String>::class.java) ?: emptyArray()).toList(),
    )

    override suspend fun find(id: UUID): ProjectRef? =
        db.sql("$select WHERE id = :id").bind("id", id).map { row, _ -> map(row) }.one().awaitSingleOrNull()

    override suspend fun firstOfOrganization(organizationId: UUID): ProjectRef? =
        db.sql("$select WHERE organization_id = :org ORDER BY created_at LIMIT 1").bind("org", organizationId)
            .map { row, _ -> map(row) }.one().awaitSingleOrNull()
}
