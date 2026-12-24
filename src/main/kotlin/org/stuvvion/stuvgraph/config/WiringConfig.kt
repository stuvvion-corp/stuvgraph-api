package org.stuvvion.stuvgraph.config

import java.time.Clock
import java.time.Duration
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatModel
import org.springframework.ai.embedding.EmbeddingModel
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacPreviewTokens
import org.stuvvion.stuvgraph.access.application.PreviewTokens
import org.stuvvion.stuvgraph.commerce.adapter.output.http.StoreApiCatalog
import org.stuvvion.stuvgraph.commerce.application.CommerceService
import org.stuvvion.stuvgraph.content.application.PreviewService
import org.stuvvion.stuvgraph.mcp.application.McpTools
import org.stuvvion.stuvgraph.access.adapter.output.persistence.R2dbcApiKeyRepository
import org.stuvvion.stuvgraph.access.adapter.output.persistence.R2dbcProjectRepository
import org.stuvvion.stuvgraph.access.application.AccessService
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.ai.adapter.output.bedrock.BedrockEmbedder
import org.stuvvion.stuvgraph.ai.adapter.output.bedrock.BedrockTextModel
import org.stuvvion.stuvgraph.ai.adapter.output.bedrock.RoutingTextModel
import org.stuvvion.stuvgraph.ai.adapter.input.scheduler.AiJobScheduler
import org.stuvvion.stuvgraph.ai.adapter.output.persistence.R2dbcAiJobRepository
import org.stuvvion.stuvgraph.ai.adapter.output.persistence.R2dbcAiLedger
import org.stuvvion.stuvgraph.ai.adapter.output.persistence.R2dbcEmbeddingStore
import org.stuvvion.stuvgraph.ai.application.AiBatchService
import org.stuvvion.stuvgraph.ai.application.AiLimits
import org.stuvvion.stuvgraph.ai.application.AiService
import org.stuvvion.stuvgraph.ai.application.SemanticSearchService
import org.stuvvion.stuvgraph.ai.application.port.AiLedger
import org.stuvvion.stuvgraph.ai.application.port.Embedder
import org.stuvvion.stuvgraph.ai.application.port.TextModel
import org.stuvvion.stuvgraph.content.adapter.output.persistence.R2dbcContentTypeRepository
import org.stuvvion.stuvgraph.content.adapter.output.persistence.R2dbcEntryRepository
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.port.ContentTypeRepository
import org.stuvvion.stuvgraph.content.application.port.EntryRepository
import org.stuvvion.stuvgraph.access.adapter.output.management.ManagementLaunchCodeValidator
import org.stuvvion.stuvgraph.access.adapter.output.management.ManagementProfileDirectory
import org.stuvvion.stuvgraph.access.application.ProfileDirectory
import org.stuvvion.stuvgraph.access.adapter.output.security.HmacStudioTokenIssuer
import org.stuvvion.stuvgraph.access.application.StudioSessionService
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ManagementEntitlementSource
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ManagementUsageReporter
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ServiceTokenProvider
import org.stuvvion.stuvgraph.editorial.adapter.output.persistence.R2dbcCommentRepository
import org.stuvvion.stuvgraph.editorial.adapter.output.persistence.R2dbcReleaseRepository
import org.stuvvion.stuvgraph.editorial.adapter.output.persistence.R2dbcWorkflowRepository
import org.stuvvion.stuvgraph.editorial.adapter.output.persistence.ReactiveUnitOfWork
import org.stuvvion.stuvgraph.editorial.application.ApprovalGate
import org.stuvvion.stuvgraph.editorial.application.ApprovalService
import org.stuvvion.stuvgraph.editorial.application.CommentService
import org.stuvvion.stuvgraph.editorial.application.ReleaseService
import org.stuvvion.stuvgraph.editorial.application.port.WorkflowRepository
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.entitlements.api.UsageReporter
import org.stuvvion.stuvgraph.entitlements.application.CachedEntitlementsGate
import org.stuvvion.stuvgraph.entitlements.application.EntitlementSource
import org.stuvvion.stuvgraph.entitlements.application.PlanLimits
import org.stuvvion.stuvgraph.experiments.adapter.output.persistence.R2dbcExperimentRepository
import org.stuvvion.stuvgraph.experiments.application.ExperimentRepository
import org.stuvvion.stuvgraph.experiments.application.ExperimentService
import org.stuvvion.stuvgraph.observability.adapter.input.scheduler.ObservabilityScheduler
import org.stuvvion.stuvgraph.observability.adapter.input.web.RequestLogFilter
import org.stuvvion.stuvgraph.observability.adapter.output.persistence.R2dbcRequestLogRepository
import org.stuvvion.stuvgraph.observability.adapter.output.persistence.R2dbcSiteRepository
import org.stuvvion.stuvgraph.observability.adapter.output.persistence.R2dbcWebEventRepository
import org.stuvvion.stuvgraph.observability.application.ObservabilityService
import org.stuvvion.stuvgraph.observability.application.RequestLogBuffer
import org.stuvvion.stuvgraph.observability.application.RequestLogRepository
import org.stuvvion.stuvgraph.observability.application.Retention
import org.stuvvion.stuvgraph.observability.application.SiteRepository
import org.stuvvion.stuvgraph.observability.application.VariantEventBuffer
import org.stuvvion.stuvgraph.observability.application.WebAnalyticsService
import org.stuvvion.stuvgraph.observability.application.WebEventBuffer
import org.stuvvion.stuvgraph.observability.application.WebEventRepository
import org.stuvvion.stuvgraph.outbox.adapter.input.scheduler.EmbeddingIndexHandler
import org.stuvvion.stuvgraph.outbox.adapter.input.scheduler.StuvgraphSchedulers
import org.stuvvion.stuvgraph.outbox.adapter.output.persistence.R2dbcOutboxRepository
import org.stuvvion.stuvgraph.outbox.application.OutboxContentEvents
import org.stuvvion.stuvgraph.outbox.application.OutboxRelay
import org.stuvvion.stuvgraph.outbox.application.OutboxRepository

/** Único lugar donde se ensamblan puertos y adaptadores (dependencias explícitas, sin escaneo de servicios). */
import org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
import org.stuvvion.stuvgraph.shared.adapter.output.crypto.AesGcmSecretCipher
import org.stuvvion.stuvgraph.shared.domain.SecretCipher
import org.stuvvion.stuvgraph.studio.adapter.output.http.SafePageFetcher
import org.stuvvion.stuvgraph.studio.adapter.output.persistence.JacksonStudioCodec
import org.stuvvion.stuvgraph.studio.adapter.output.persistence.R2dbcBackupRepository
import org.stuvvion.stuvgraph.studio.adapter.output.persistence.R2dbcInsightRepository
import org.stuvvion.stuvgraph.studio.adapter.output.persistence.R2dbcSeoCheckRepository
import org.stuvvion.stuvgraph.studio.adapter.output.persistence.R2dbcSettingsRepository
import org.stuvvion.stuvgraph.studio.application.BackupService
import org.stuvvion.stuvgraph.studio.application.InsightService
import org.stuvvion.stuvgraph.studio.application.SeoService
import org.stuvvion.stuvgraph.studio.application.SettingsService
import org.stuvvion.stuvgraph.studio.application.StudioCodec
import org.stuvvion.stuvgraph.webhooks.adapter.input.scheduler.WebhookScheduler
import org.stuvvion.stuvgraph.webhooks.adapter.output.http.WebClientWebhookSender
import org.stuvvion.stuvgraph.webhooks.adapter.output.persistence.R2dbcDeliveryRepository
import org.stuvvion.stuvgraph.webhooks.adapter.output.persistence.R2dbcWebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.DeliveryRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher
import org.stuvvion.stuvgraph.webhooks.application.WebhookFanoutHandler
import org.stuvvion.stuvgraph.webhooks.application.WebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookService
import java.net.URI
import org.stuvvion.stuvgraph.workspace.adapter.output.persistence.R2dbcApiKeyAdminRepository
import org.stuvvion.stuvgraph.workspace.adapter.output.persistence.R2dbcProjectAdminRepository
import org.stuvvion.stuvgraph.workspace.application.WorkspaceService
import org.stuvvion.stuvgraph.compat.adapter.output.persistence.R2dbcLegacyIndex
import org.stuvvion.stuvgraph.compat.application.LegacyCompatService
import org.stuvvion.stuvgraph.media.adapter.input.scheduler.MediaScheduler
import org.stuvvion.stuvgraph.media.adapter.output.persistence.R2dbcAssetRepository
import org.stuvvion.stuvgraph.media.adapter.output.s3.S3MediaStorage
import org.stuvvion.stuvgraph.media.adapter.output.vips.VipsImageTransformer
import org.stuvvion.stuvgraph.media.application.AssetRepository
import org.stuvvion.stuvgraph.media.application.MediaService
import org.stuvvion.stuvgraph.media.application.MediaStorage
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3AsyncClient
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.presigner.S3Presigner
@Configuration
@EnableScheduling
class WiringConfig {

    @Bean fun clock(): Clock = Clock.systemUTC()

    // ---- Acceso
    @Bean fun projectRepository(db: DatabaseClient): ProjectRepository = R2dbcProjectRepository(db)
    @Bean fun accessService(db: DatabaseClient, projects: ProjectRepository, clock: Clock) = AccessService(R2dbcApiKeyRepository(db), projects, clock)

    // ---- Management (plan + uso)
    @Bean fun managementWebClient(builder: WebClient.Builder, @Value("\${stuvgraph.management.base-url:}") baseUrl: String): WebClient =
        builder.baseUrl(baseUrl.trimEnd('/')).build()

    @Bean fun serviceTokenProvider(
        web: WebClient, clock: Clock,
        @Value("\${stuvgraph.management.token-url:}") tokenUrl: String,
        @Value("\${stuvgraph.management.client-id:stuvvion-stuvgraph}") clientId: String,
        @Value("\${stuvgraph.management.client-secret:}") secret: String,
    ) = ServiceTokenProvider(web, tokenUrl, clientId, secret, clock)

    @Bean fun profileDirectory(web: WebClient, clock: Clock): ProfileDirectory = ManagementProfileDirectory(web, clock)

    // ---- Studio: entrada desde Manager (código de un solo uso) y sesión propia del panel
    @Bean fun studioTokenIssuer(
        clock: Clock,
        @Value("\${stuvgraph.security.encryption-key:}") key: String,
        @Value("\${stuvgraph.studio.session-ttl:PT8H}") ttl: Duration,
    ) = HmacStudioTokenIssuer(HmacStudioTokenIssuer.deriveKey(key), ttl, clock)

    @Bean fun previewTokens(clock: Clock, @Value("\${stuvgraph.security.encryption-key:}") key: String): PreviewTokens =
        HmacPreviewTokens(HmacStudioTokenIssuer.deriveKey(key, HmacStudioTokenIssuer.PREVIEW_LABEL), clock)

    @Bean fun studioSessionService(web: WebClient, tokens: ServiceTokenProvider, issuer: HmacStudioTokenIssuer) =
        StudioSessionService(ManagementLaunchCodeValidator(web) { force -> tokens.token(force) }, issuer)

    /** `stuvgraph.management.enabled=false` SOLO en desarrollo local: concede todo sin consultar a Management. */
    @Bean fun entitlementSource(
        @Value("\${stuvgraph.management.enabled:true}") enabled: Boolean,
        web: WebClient, tokens: ServiceTokenProvider, @Value("\${stuvgraph.management.app-key:stuvgraph}") appKey: String,
    ): EntitlementSource = if (enabled) ManagementEntitlementSource(web, tokens, appKey) else EntitlementSource { OrgEntitlements.UNLIMITED }

    @Bean fun entitlementsGate(
        source: EntitlementSource, clock: Clock,
        @Value("\${stuvgraph.management.entitlements-ttl:PT2M}") ttl: Duration,
        @Value("\${stuvgraph.management.entitlements-stale-grace:PT24H}") grace: Duration,
    ): EntitlementsGate = CachedEntitlementsGate(source, clock, ttl, grace)

    @Bean fun usageReporter(
        @Value("\${stuvgraph.management.enabled:true}") enabled: Boolean,
        web: WebClient, tokens: ServiceTokenProvider, clock: Clock, @Value("\${stuvgraph.management.app-key:stuvgraph}") appKey: String,
    ): UsageReporter = if (enabled) ManagementUsageReporter(web, tokens, appKey, clock) else UsageReporter { _, _, _, _, _ -> }

    @Bean fun planLimits(gate: EntitlementsGate, db: DatabaseClient) = PlanLimits(gate, db)

    // ---- Contenido
    @Bean fun contentTypeRepository(db: DatabaseClient): ContentTypeRepository = R2dbcContentTypeRepository(db)
    @Bean fun entryRepository(db: DatabaseClient): EntryRepository = R2dbcEntryRepository(db)
    @Bean fun outboxRepository(db: DatabaseClient): OutboxRepository = R2dbcOutboxRepository(db)

    @Bean fun contentService(types: ContentTypeRepository, entries: EntryRepository, projects: ProjectRepository, outbox: OutboxRepository, limits: PlanLimits, clock: Clock, workflows: WorkflowRepository) =
        ContentService(types, entries, projects, OutboxContentEvents(outbox), limits, clock, ApprovalGate(workflows))

    // ---- Trabajo editorial: aprobaciones, publicaciones en grupo y comentarios
    @Bean fun workflowRepository(db: DatabaseClient): WorkflowRepository = R2dbcWorkflowRepository(db)
    @Bean fun approvalService(workflows: WorkflowRepository, content: ContentService) = ApprovalService(workflows, content)
    @Bean fun releaseService(db: DatabaseClient, content: ContentService, projects: ProjectRepository, workflows: WorkflowRepository, tx: TransactionalOperator, clock: Clock) =
        ReleaseService(R2dbcReleaseRepository(db), content, projects, ApprovalGate(workflows), ReactiveUnitOfWork(tx), clock)
    @Bean fun commentService(db: DatabaseClient, content: ContentService) = CommentService(R2dbcCommentRepository(db), content)

    @Bean fun previewService(content: ContentService, projects: ProjectRepository, tokens: PreviewTokens, settings: SettingsService) =
        PreviewService(content, projects, tokens, { settings.value(it, "general", "preview_url") as? String })

    /** Herramientas para asistentes de IA (MCP). */
    @Bean fun mcpTools(content: ContentService, projects: ProjectRepository, previews: PreviewService, search: SemanticSearchService) = McpTools(content, projects, previews, search)

    // ---- IA (Amazon Bedrock)
    @Bean fun textModel(
        chatModel: ChatModel, @Value("\${stuvgraph.ai.chat-model}") modelId: String,
        @Value("\${stuvgraph.ai.vision-model:}") visionId: String,
    ): TextModel {
        val client = ChatClient.create(chatModel)
        val text = BedrockTextModel(client, modelId)
        return if (visionId.isBlank() || visionId == modelId) text else RoutingTextModel(text, BedrockTextModel(client, visionId))
    }

    @Bean fun embedder(embeddingModel: EmbeddingModel, @Value("\${stuvgraph.ai.embedding-model}") modelId: String): Embedder = BedrockEmbedder(embeddingModel, modelId)

    @Bean fun aiLedger(db: DatabaseClient): AiLedger = R2dbcAiLedger(db)

    @Bean fun aiService(model: TextModel, ledger: AiLedger, gate: EntitlementsGate, content: ContentService, clock: Clock,
                        @Value("\${stuvgraph.ai.max-output-tokens:2000}") maxOut: Int,
                        @Value("\${stuvgraph.ai.vision-monthly-limit:30}") visionLimit: Int) =
        AiService(model, ledger, gate, content, clock, AiLimits(maxOutputTokens = maxOut, visionMonthlyLimit = visionLimit))

    @Bean fun aiBatchService(db: DatabaseClient, ai: AiService, content: ContentService, projects: ProjectRepository) = AiBatchService(R2dbcAiJobRepository(db), ai, content, projects)
    @Bean fun aiJobScheduler(batch: AiBatchService) = AiJobScheduler(batch)

    @Bean fun semanticSearchService(embedder: Embedder, db: DatabaseClient, entries: EntryRepository, types: ContentTypeRepository, projects: ProjectRepository, content: ContentService, ai: AiService) =
        SemanticSearchService(embedder, R2dbcEmbeddingStore(db), entries, types, projects, content, ai)

    // ---- Outbox y tareas periódicas
    @Bean fun outboxRelay(outbox: OutboxRepository, search: SemanticSearchService, projects: ProjectRepository, gate: EntitlementsGate, ledger: AiLedger, embedder: Embedder,
                          webhooks: WebhookRepository, deliveries: DeliveryRepository, clock: Clock) =
        OutboxRelay(outbox, listOf(WebhookFanoutHandler(webhooks, deliveries), EmbeddingIndexHandler(search, projects, gate, ledger, embedder.modelId)), clock)

    // ---- Webhooks (secreto cifrado con STUVGRAPH_ENCRYPTION_KEY; destinos internos bloqueados salvo en desarrollo)
    @Bean fun secretCipher(@Value("\${stuvgraph.security.encryption-key:}") key: String): SecretCipher = AesGcmSecretCipher(key)
    @Bean fun webhookRepository(db: DatabaseClient): WebhookRepository = R2dbcWebhookRepository(db)
    @Bean fun deliveryRepository(db: DatabaseClient): DeliveryRepository = R2dbcDeliveryRepository(db)
    @Bean fun webhookDispatcher(
        webhooks: WebhookRepository, deliveries: DeliveryRepository, cipher: SecretCipher, clock: Clock,
        @Value("\${stuvgraph.webhooks.allow-private-targets:false}") allowPrivate: Boolean,
    ) = WebhookDispatcher(webhooks, deliveries, cipher, WebClientWebhookSender(allowPrivate), { JsonCodec.mapper.writeValueAsBytes(it) }, clock)
    @Bean fun workspaceService(db: DatabaseClient, limits: PlanLimits, clock: Clock) =
        WorkspaceService(R2dbcProjectAdminRepository(db), R2dbcApiKeyAdminRepository(db), limits, clock)

    @Bean fun webhookService(
        webhooks: WebhookRepository, deliveries: DeliveryRepository, cipher: SecretCipher, dispatcher: WebhookDispatcher, limits: PlanLimits,
        @Value("\${stuvgraph.webhooks.allow-private-targets:false}") allowPrivate: Boolean,
    ) = WebhookService(webhooks, deliveries, cipher, dispatcher, limits, allowInternalTargets = allowPrivate)
    @Bean fun webhookScheduler(dispatcher: WebhookDispatcher) = WebhookScheduler(dispatcher)

    // ---- Observabilidad: peticiones hechas con clave API
    @Bean fun requestLogRepository(db: DatabaseClient): RequestLogRepository = R2dbcRequestLogRepository(db)
    @Bean fun requestLogBuffer(logs: RequestLogRepository) = RequestLogBuffer(logs)
    @Bean fun requestLogFilter(buffer: RequestLogBuffer, clock: Clock) = RequestLogFilter(buffer, clock)
    @Bean fun observabilityService(logs: RequestLogRepository, retention: Retention, clock: Clock) = ObservabilityService(logs, retention, clock)
    @Bean fun retention(gate: EntitlementsGate, clock: Clock) = Retention(gate, clock)
    // Visitas y Web Vitals de los sitios del cliente
    @Bean fun siteRepository(db: DatabaseClient): SiteRepository = R2dbcSiteRepository(db)
    @Bean fun webEventRepository(db: DatabaseClient): WebEventRepository = R2dbcWebEventRepository(db)
    @Bean fun webEventBuffer(events: WebEventRepository) = WebEventBuffer(events)
    @Bean fun webAnalyticsService(sites: SiteRepository, events: WebEventRepository, buffer: WebEventBuffer, limits: PlanLimits, retention: Retention, clock: Clock, variants: VariantEventBuffer) =
        WebAnalyticsService(sites, events, buffer, limits, retention, clock, variants = variants)
    @Bean fun observabilityScheduler(requests: RequestLogBuffer, web: WebEventBuffer, variants: VariantEventBuffer, retention: Retention, logs: RequestLogRepository, events: WebEventRepository) =
        ObservabilityScheduler(listOf(requests, web, variants), retention, listOf(logs, events))

    // ---- Pruebas A/B: variantes de una entrada; los avisos llegan por el mismo script que las visitas
    @Bean fun experimentRepository(db: DatabaseClient): ExperimentRepository = R2dbcExperimentRepository(db)
    @Bean fun variantEventBuffer(experiments: ExperimentRepository) = VariantEventBuffer(experiments)
    @Bean fun experimentService(experiments: ExperimentRepository, content: ContentService, projects: ProjectRepository, workflows: WorkflowRepository) =
        ExperimentService(experiments, content, projects, ApprovalGate(workflows))

    // ---- Módulos del panel (Studio): ajustes, herramientas SEO, recomendaciones y copias de seguridad
    @Bean fun studioCodec(): StudioCodec = JacksonStudioCodec()
    @Bean fun settingsService(db: DatabaseClient, cipher: SecretCipher, codec: StudioCodec) = SettingsService(R2dbcSettingsRepository(db), cipher, codec)
    @Bean fun seoService(db: DatabaseClient, @Value("\${stuvgraph.webhooks.allow-private-targets:false}") allowPrivate: Boolean) =
        SeoService(R2dbcSeoCheckRepository(db), SafePageFetcher(allowPrivate))
    @Bean fun insightService(content: ContentService, db: DatabaseClient, clock: Clock) = InsightService(content, R2dbcInsightRepository(db), clock)
    @Bean fun backupService(content: ContentService, db: DatabaseClient, settings: SettingsService, codec: StudioCodec, clock: Clock) =
        BackupService(content, R2dbcBackupRepository(db), settings, codec, clock)

    // ---- StuvCommerce: productos de la tienda conectada, para elegirlos dentro del contenido
    @Bean fun commerceService(settings: SettingsService, @Value("\${stuvgraph.commerce.base-url}") baseUrl: String) = CommerceService(settings, StoreApiCatalog(baseUrl))

    // ---- Medios (S3 privado; rol IAM de la instancia). Sin bucket configurado, las rutas de medios responden 503.
    @Bean fun mediaStorage(
        @Value("\${stuvgraph.media.bucket:}") bucket: String,
        @Value("\${stuvgraph.media.region:us-east-1}") region: String,
        @Value("\${stuvgraph.media.endpoint:}") endpoint: String,
    ): MediaStorage {
        if (bucket.isBlank()) return S3MediaStorage(null, null, "")
        val r = Region.of(region)
        val client = S3AsyncClient.builder().region(r).apply {
            if (endpoint.isNotBlank()) endpointOverride(URI(endpoint)).forcePathStyle(true)
        }.build()
        val presigner = S3Presigner.builder().region(r).apply {
            if (endpoint.isNotBlank()) endpointOverride(URI(endpoint)).serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
        }.build()
        return S3MediaStorage(client, presigner, bucket)
    }
    // ---- Compatibilidad de lectura con la API JSON:API del CMS Laravel (corte sin cambios en los sitios).
    @Bean fun legacyCompatService(content: ContentService, projects: ProjectRepository, db: DatabaseClient,
                                  @Value("\${stuvgraph.compat.public-base-url:}") base: String) =
        LegacyCompatService(content, projects, R2dbcLegacyIndex(db), base)
    @Bean fun assetRepository(db: DatabaseClient): AssetRepository = R2dbcAssetRepository(db)
    @Bean fun mediaService(assets: AssetRepository, storage: MediaStorage, outbox: OutboxRepository, clock: Clock,
                           @Value("\${stuvgraph.media.max-bytes:}") maxBytes: String, @Value("\${stuvgraph.media.cdn-url:}") cdnUrl: String) =
        MediaService(assets, storage, outbox, clock, maxBytes.trim().toLongOrNull()?.takeIf { it > 0 } ?: 52_428_800L, images = VipsImageTransformer(), cdnUrl = cdnUrl.trim())
    @Bean fun mediaScheduler(media: MediaService) = MediaScheduler(media)

    @Bean fun schedulers(relay: OutboxRelay, content: ContentService, releases: ReleaseService, ledger: AiLedger, usage: UsageReporter) = StuvgraphSchedulers(relay, content, releases, ledger, usage)
}
