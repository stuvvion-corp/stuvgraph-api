package org.stuvvion.stuvgraph.workspace.adapter.output.persistence

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.reactor.awaitSingle
import kotlinx.coroutines.reactor.awaitSingleOrNull
import org.springframework.r2dbc.core.DatabaseClient
import org.stuvvion.stuvgraph.workspace.application.ApiKeyAdminRepository
import org.stuvvion.stuvgraph.workspace.application.ProjectAdminRepository
import org.stuvvion.stuvgraph.workspace.domain.ApiKeyView
import org.stuvvion.stuvgraph.workspace.domain.Project

private fun OffsetDateTime?.instant(): Instant? = this?.toInstant()

class R2dbcProjectAdminRepository(private val db: DatabaseClient) : ProjectAdminRepository {
    private val cols = "id, organization_id, name, slug, default_locale, locales, created_at"
    private fun map(r: io.r2dbc.spi.Row) = Project(
        r.get("id", UUID::class.java)!!, r.get("organization_id", UUID::class.java)!!, r.get("name", String::class.java)!!,
        r.get("slug", String::class.java)!!, r.get("default_locale", String::class.java)!!,
        (r.get("locales", Array<String>::class.java) ?: emptyArray()).toList(), r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
    )

    override suspend fun listByOrganization(organizationId: UUID) =
        db.sql("SELECT $cols FROM projects WHERE organization_id = :o ORDER BY created_at").bind("o", organizationId).map { r, _ -> map(r) }.all().asFlow().toList()

    override suspend fun find(organizationId: UUID, id: UUID) =
        db.sql("SELECT $cols FROM projects WHERE organization_id = :o AND id = :id").bind("o", organizationId).bind("id", id).map { r, _ -> map(r) }.one().awaitSingleOrNull()

    override suspend fun slugTaken(organizationId: UUID, slug: String) =
        db.sql("SELECT 1 FROM projects WHERE organization_id = :o AND slug = :s").bind("o", organizationId).bind("s", slug).map { _, _ -> 1 }.one().awaitSingleOrNull() != null

    override suspend fun insert(organizationId: UUID, name: String, slug: String, defaultLocale: String, locales: List<String>) =
        db.sql("INSERT INTO projects (organization_id, name, slug, default_locale, locales) VALUES (:o, :n, :s, :d, :l) RETURNING $cols")
            .bind("o", organizationId).bind("n", name).bind("s", slug).bind("d", defaultLocale).bind("l", locales.toTypedArray())
            .map { r, _ -> map(r) }.one().awaitSingle()

    override suspend fun update(organizationId: UUID, id: UUID, name: String, defaultLocale: String, locales: List<String>) =
        db.sql("UPDATE projects SET name = :n, default_locale = :d, locales = :l, updated_at = now() WHERE organization_id = :o AND id = :id RETURNING $cols")
            .bind("n", name).bind("d", defaultLocale).bind("l", locales.toTypedArray()).bind("o", organizationId).bind("id", id)
            .map { r, _ -> map(r) }.one().awaitSingleOrNull()
}

class R2dbcApiKeyAdminRepository(private val db: DatabaseClient) : ApiKeyAdminRepository {
    private val cols = "id, name, environment, key_prefix, abilities, expires_at, last_used_at, revoked_at, created_at"
    private fun map(r: io.r2dbc.spi.Row) = ApiKeyView(
        r.get("id", UUID::class.java)!!, r.get("name", String::class.java)!!, r.get("environment", String::class.java)!!,
        r.get("key_prefix", String::class.java)!!, (r.get("abilities", Array<String>::class.java) ?: emptyArray()).toList(),
        r.get("expires_at", OffsetDateTime::class.java).instant(), r.get("last_used_at", OffsetDateTime::class.java).instant(),
        r.get("revoked_at", OffsetDateTime::class.java).instant(), r.get("created_at", OffsetDateTime::class.java)!!.toInstant(),
    )

    override suspend fun list(projectId: UUID) =
        db.sql("SELECT $cols FROM api_keys WHERE project_id = :p ORDER BY created_at DESC").bind("p", projectId).map { r, _ -> map(r) }.all().asFlow().toList()

    override suspend fun insert(projectId: UUID, name: String, environment: String, prefix: String, tokenHash: String, abilities: List<String>, expiresAt: Instant?): ApiKeyView {
        var spec = db.sql("INSERT INTO api_keys (project_id, name, environment, key_prefix, token_hash, abilities, expires_at) VALUES (:p, :n, :e, :pre, :h, :a, :x) RETURNING $cols")
            .bind("p", projectId).bind("n", name).bind("e", environment).bind("pre", prefix).bind("h", tokenHash).bind("a", abilities.toTypedArray())
        spec = if (expiresAt == null) spec.bindNull("x", OffsetDateTime::class.java) else spec.bind("x", OffsetDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
        return spec.map { r, _ -> map(r) }.one().awaitSingle()
    }

    override suspend fun revoke(projectId: UUID, id: UUID, at: Instant) =
        db.sql("UPDATE api_keys SET revoked_at = coalesce(revoked_at, :at) WHERE project_id = :p AND id = :id")
            .bind("at", OffsetDateTime.ofInstant(at, ZoneOffset.UTC)).bind("p", projectId).bind("id", id).fetch().rowsUpdated().awaitSingle() > 0
}
