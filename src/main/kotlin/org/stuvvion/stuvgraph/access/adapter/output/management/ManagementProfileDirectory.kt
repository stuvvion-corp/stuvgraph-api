package org.stuvvion.stuvgraph.access.adapter.output.management

import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import org.slf4j.LoggerFactory
import org.springframework.web.reactive.function.client.WebClient
import org.springframework.web.reactive.function.client.awaitBody
import org.stuvvion.stuvgraph.access.application.Profile
import org.stuvvion.stuvgraph.access.application.ProfileDirectory

/**
 * GET /api/v1/tenant/me en Management con el mismo token de la persona (el JWT de Management no lleva nombre ni correo).
 * Se guarda en memoria 10 minutos por persona; si Management falla se devuelve null y la sesión sigue funcionando.
 */
class ManagementProfileDirectory(private val web: WebClient, private val clock: Clock, private val ttl: Duration = Duration.ofMinutes(10)) : ProfileDirectory {
    private val log = LoggerFactory.getLogger(javaClass)
    private val cache = ConcurrentHashMap<String, Pair<Instant, Profile>>()

    override suspend fun forBearer(subject: String, bearer: String): Profile? {
        val now = clock.instant()
        cache[subject]?.takeIf { it.first.isAfter(now) }?.let { return it.second }
        val body: Map<String, Any?> = try {
            web.get().uri("/api/v1/tenant/me").headers { it.setBearerAuth(bearer) }.retrieve().awaitBody()
        } catch (e: Exception) {
            log.warn("No se pudo leer el perfil en Management: {}", e.javaClass.simpleName)
            return null
        }
        val profile = Profile((body["displayName"] as? String).orEmpty().trim(), (body["email"] as? String).orEmpty().trim())
        if (profile.name.isEmpty() && profile.email.isEmpty()) return null
        if (cache.size > 5_000) cache.clear()
        cache[subject] = now.plus(ttl) to profile
        return profile
    }
}
