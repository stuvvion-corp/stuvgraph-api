package org.stuvvion.stuvgraph.config

import java.util.UUID
import kotlinx.coroutines.reactor.awaitSingleOrNull
import kotlinx.coroutines.reactor.mono
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.annotation.Order
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.security.authentication.BadCredentialsException
import org.springframework.security.authentication.ReactiveAuthenticationManager
import org.springframework.security.authentication.UserDetailsRepositoryReactiveAuthenticationManager
import org.springframework.security.config.annotation.web.reactive.EnableWebFluxSecurity
import org.springframework.security.config.web.server.SecurityWebFiltersOrder
import org.springframework.security.config.web.server.ServerHttpSecurity
import org.springframework.security.core.Authentication
import org.springframework.security.core.userdetails.MapReactiveUserDetailsService
import org.springframework.security.core.userdetails.User
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.OAuth2TokenValidator
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtValidators
import org.springframework.security.oauth2.jose.jws.MacAlgorithm
import org.springframework.security.oauth2.jwt.NimbusReactiveJwtDecoder
import org.springframework.security.oauth2.jwt.ReactiveJwtDecoder
import org.springframework.security.web.server.SecurityWebFilterChain
import org.springframework.security.web.server.authentication.AuthenticationWebFilter
import org.springframework.security.web.server.authentication.HttpStatusServerEntryPoint
import org.springframework.security.web.server.authentication.ServerAuthenticationEntryPointFailureHandler
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers
import org.springframework.web.cors.CorsConfiguration
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource
import org.stuvvion.stuvgraph.access.adapter.input.web.OrganizationAuthentication
import org.stuvvion.stuvgraph.access.adapter.input.web.PendingCredential
import org.stuvvion.stuvgraph.access.adapter.input.web.ProjectAuthentication
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacStudioTokenIssuer
import org.stuvvion.stuvgraph.access.application.AccessService
import org.stuvvion.stuvgraph.access.application.PreviewTokens
import org.stuvvion.stuvgraph.access.domain.PanelUser
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import reactor.core.publisher.Mono

/**
 * Cadenas independientes:
 *  - rutas /api y /graphql → `Authorization: Bearer <cms_*|JWT de Management>`; no hay lecturas anónimas.
 *  - rutas públicas de medios (/api/v1/public/media/…) → sin credencial, solo GET (redirección a S3 de archivos listos; id = UUID aleatorio).
 *  - /api/v1/public/observability/… → sin credencial: el script del sitio del cliente y la recepción de sus eventos.
 *  - /actuator/prometheus → basic (scraper).
 *  - resto → solo /actuator/health; todo lo demás denegado.
 */
@Configuration
@EnableWebFluxSecurity
class SecurityConfig {

    @Bean @Order(0)
    fun metricsChain(
        http: ServerHttpSecurity,
        @Value("\${stuvgraph.metrics.username:prometheus}") username: String,
        @Value("\${stuvgraph.metrics.password:}") password: String,
    ): SecurityWebFilterChain {
        val encoder = BCryptPasswordEncoder()
        val users = MapReactiveUserDetailsService(User.withUsername(username).password(encoder.encode(password.ifBlank { UUID.randomUUID().toString() })).roles("METRICS").build())
        val manager = UserDetailsRepositoryReactiveAuthenticationManager(users).apply { setPasswordEncoder(encoder) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/actuator/prometheus"))
            .csrf { it.disable() }.formLogin { it.disable() }.logout { it.disable() }
            .authenticationManager(manager).httpBasic { }
            .authorizeExchange { it.anyExchange().hasRole("METRICS") }.build()
    }

    @Bean @Order(0)
    fun publicMediaChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/v1/public/media/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange { it.pathMatchers(HttpMethod.GET, "/api/v1/public/media/**").permitAll().anyExchange().denyAll() }.build()

    /** Contenido publicado de los tipos con `publicRead`. Sin cookies ni credenciales: se puede leer desde cualquier origen. */
    @Bean @Order(0)
    fun publicContentChain(http: ServerHttpSecurity): SecurityWebFilterChain {
        val cors = CorsConfiguration().apply { allowedOrigins = listOf("*"); allowedMethods = listOf("GET"); allowedHeaders = listOf("If-None-Match"); maxAge = 86_400 }
        val source = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/**", cors) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/v1/public/content/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .headers { h -> h.cache { it.disable() } } // las cabeceras de caché las pone el controlador
            .authorizeExchange { it.pathMatchers(HttpMethod.GET, "/api/v1/public/content/**").permitAll().anyExchange().denyAll() }.build()
    }

    /** La llaman los navegadores de los visitantes desde cualquier dominio; `WebAnalyticsService` comprueba la clave del sitio y el origen. */
    @Bean @Order(0)
    fun publicObservabilityChain(http: ServerHttpSecurity): SecurityWebFilterChain =
        http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("$PUBLIC_OBSERVABILITY/**"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .authorizeExchange {
                it.pathMatchers(HttpMethod.GET, "$PUBLIC_OBSERVABILITY/sdk.js").permitAll()
                    .pathMatchers(HttpMethod.POST, "$PUBLIC_OBSERVABILITY/events").permitAll().anyExchange().denyAll()
            }.build()

    @Bean @Order(1)
    fun apiChain(
        http: ServerHttpSecurity,
        access: AccessService,
        decoder: ReactiveJwtDecoder,
        previews: PreviewTokens,
        @Value("\${stuvgraph.cors.allowed-origins:}") origins: List<String>,
    ): SecurityWebFilterChain {
        /** Un token de vista previa inválido, caducado o de otro proyecto rechaza la petición: el sitio debe salir del modo vista previa. */
        fun ProjectContext.withPreview(token: String?): ProjectContext {
            if (token.isNullOrBlank()) return this
            val grant = previews.verify(token)?.takeIf { it.projectId == projectId } ?: throw BadCredentialsException("invalid preview token")
            return copy(previewEntryId = grant.entryId)
        }
        val manager = ReactiveAuthenticationManager { auth ->
            mono<Authentication> {
                val pending = auth as PendingCredential
                val token = pending.bearer
                if (token.startsWith("cms_")) {
                    ProjectAuthentication((access.fromApiKey(token) ?: throw BadCredentialsException("invalid credentials")).withPreview(pending.previewToken))
                } else {
                    val jwt = try { decoder.decode(token).awaitSingleOrNull() } catch (e: Exception) { null }
                        ?: throw BadCredentialsException("invalid token")
                    val user = PanelUser(jwt.subject!!, UUID.fromString(jwt.getClaimAsString("org_id")), jwt.getClaimAsString("role")!!, jwt.getClaimAsString("name"), jwt.getClaimAsString("email"))
                    val project = pending.projectHeader?.let { runCatching { UUID.fromString(it) }.getOrNull() ?: throw BadCredentialsException("invalid project") }
                    val ctx = access.fromManagementUser(user.subject, user.organizationId, user.role, project)
                    when {
                        ctx != null -> ProjectAuthentication(ctx.withPreview(pending.previewToken), user)
                        // Organización sin proyectos todavía: sesión de organización (solo /api/v1/projects).
                        project == null -> OrganizationAuthentication(user)
                        else -> throw BadCredentialsException("invalid credentials")
                    }
                }
            }
        }
        val filter = AuthenticationWebFilter(manager).apply {
            setServerAuthenticationConverter { ex ->
                val header = ex.request.headers.getFirst(HttpHeaders.AUTHORIZATION)
                if (header == null || !header.startsWith("Bearer ", ignoreCase = true)) Mono.empty()
                else Mono.just(PendingCredential(header.substring(7).trim(), ex.request.headers.getFirst("X-Project-Id"), ex.request.headers.getFirst("X-Preview-Token")))
            }
            setAuthenticationFailureHandler(ServerAuthenticationEntryPointFailureHandler(HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED)))
        }
        val cors = CorsConfiguration().apply {
            allowedOrigins = origins.filter { it.isNotBlank() }
            allowedMethods = listOf("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")
            allowedHeaders = listOf("Authorization", "Content-Type", "Accept", "Accept-Language", "X-Locale", "X-Project-Id", "X-Preview-Token", "X-Correlation-Id")
            maxAge = 600
        }
        val source = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/**", cors) }
        return http.securityMatcher(ServerWebExchangeMatchers.pathMatchers("/api/**", "/graphql"))
            .csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .addFilterAt(filter, SecurityWebFiltersOrder.AUTHENTICATION)
            .authorizeExchange { it.pathMatchers(HttpMethod.OPTIONS).permitAll().pathMatchers(HttpMethod.POST, "/api/v1/sso/exchange").permitAll().anyExchange().authenticated() }
            .exceptionHandling { it.authenticationEntryPoint(HttpStatusServerEntryPoint(HttpStatus.UNAUTHORIZED)) }
            .build()
    }

    @Bean @Order(2)
    fun defaultChain(http: ServerHttpSecurity): SecurityWebFilterChain {
        // El OpenAPI es público y Studio (otro origen) lo lee desde el navegador para listar los endpoints.
        val docsCors = CorsConfiguration().apply { allowedOrigins = listOf("*"); allowedMethods = listOf("GET") }
        val source = UrlBasedCorsConfigurationSource().apply { registerCorsConfiguration("/v3/api-docs/**", docsCors) }
        return http.csrf { it.disable() }.formLogin { it.disable() }.httpBasic { it.disable() }.logout { it.disable() }
            .cors { it.configurationSource(source) }
            .authorizeExchange { it.pathMatchers("/actuator/health", "/actuator/health/**").permitAll().pathMatchers(HttpMethod.GET, "/v3/api-docs", "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**", "/webjars/**", "/docs/graphql/schema.graphqls").permitAll().anyExchange().denyAll() }.build()
    }

    /**
     * JWT del panel: el de cliente de Management (RS256, JWKS, issuer de Management) o la sesión de Studio emitida
     * tras el SSO (HS256, issuer `stuvgraph-studio`). En ambos: firma, caducidad, issuer, `org_id` UUID, `role` y `sub`.
     */
    @Bean
    fun tenantJwtDecoder(
        @Value("\${stuvgraph.security.jwks-uri}") jwksUri: String,
        @Value("\${stuvgraph.security.tenant-issuer:stuvvion-management-tenant}") issuer: String,
        @Value("\${stuvgraph.security.encryption-key:}") encryptionKey: String,
    ): ReactiveJwtDecoder {
        val claims = OAuth2TokenValidator<Jwt> { jwt ->
            val org = jwt.getClaimAsString("org_id")
            val ok = org != null && runCatching { UUID.fromString(org) }.isSuccess && !jwt.getClaimAsString("role").isNullOrBlank() && !jwt.subject.isNullOrBlank()
            if (ok) OAuth2TokenValidatorResult.success() else OAuth2TokenValidatorResult.failure(OAuth2Error("invalid_token", "missing organization, role or subject", null))
        }
        val management = NimbusReactiveJwtDecoder.withJwkSetUri(jwksUri).build().apply {
            setJwtValidator(DelegatingOAuth2TokenValidator(JwtValidators.createDefaultWithIssuer(issuer), claims))
        }
        val studioKey = HmacStudioTokenIssuer.deriveKey(encryptionKey) ?: return management
        val studio = NimbusReactiveJwtDecoder.withSecretKey(studioKey).macAlgorithm(MacAlgorithm.HS256).build().apply {
            setJwtValidator(DelegatingOAuth2TokenValidator(JwtValidators.createDefaultWithIssuer(HmacStudioTokenIssuer.ISSUER), claims))
        }
        // La cabecera `alg` decide el verificador: nunca se prueba una firma HS256 contra las claves RSA ni al revés.
        return ReactiveJwtDecoder { token -> if (isHmac(token)) studio.decode(token) else management.decode(token) }
    }

    private companion object { const val PUBLIC_OBSERVABILITY = "/api/v1/public/observability" }

    private fun isHmac(token: String): Boolean = runCatching {
        val header = String(java.util.Base64.getUrlDecoder().decode(token.substringBefore('.')))
        Regex("\"alg\"\\s*:\\s*\"HS256\"").containsMatchIn(header)
    }.getOrDefault(false)
}

