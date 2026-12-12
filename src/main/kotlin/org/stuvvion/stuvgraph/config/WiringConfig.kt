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
import org.springframework.web.reactive.function.client.WebClient
import org.stuvvion.stuvgraph.access.adapter.output.persistence.R2dbcApiKeyRepository
import org.stuvvion.stuvgraph.access.adapter.output.persistence.R2dbcProjectRepository
import org.stuvvion.stuvgraph.access.application.AccessService
import org.stuvvion.stuvgraph.access.application.ProjectRepository
import org.stuvvion.stuvgraph.ai.adapter.output.bedrock.BedrockEmbedder
import org.stuvvion.stuvgraph.ai.adapter.output.bedrock.BedrockTextModel
import org.stuvvion.stuvgraph.ai.adapter.output.persistence.R2dbcAiLedger
import org.stuvvion.stuvgraph.ai.adapter.output.persistence.R2dbcEmbeddingStore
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
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ManagementEntitlementSource
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ManagementUsageReporter
import org.stuvvion.stuvgraph.entitlements.adapter.output.management.ServiceTokenProvider
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.entitlements.api.OrgEntitlements
import org.stuvvion.stuvgraph.entitlements.api.UsageReporter
import org.stuvvion.stuvgraph.entitlements.application.CachedEntitlementsGate
import org.stuvvion.stuvgraph.entitlements.application.EntitlementSource
import org.stuvvion.stuvgraph.entitlements.application.PlanContentLimits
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
import org.stuvvion.stuvgraph.webhooks.adapter.input.scheduler.WebhookScheduler
import org.stuvvion.stuvgraph.webhooks.adapter.output.http.WebClientWebhookSender
import org.stuvvion.stuvgraph.webhooks.adapter.output.persistence.R2dbcDeliveryRepository
import org.stuvvion.stuvgraph.webhooks.adapter.output.persistence.R2dbcWebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.DeliveryRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher
import org.stuvvion.stuvgraph.webhooks.application.WebhookFanoutHandler
import org.stuvvion.stuvgraph.webhooks.application.WebhookRepository
import org.stuvvion.stuvgraph.webhooks.application.WebhookService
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

    // ---- Contenido
    @Bean fun contentTypeRepository(db: DatabaseClient): ContentTypeRepository = R2dbcContentTypeRepository(db)
    @Bean fun entryRepository(db: DatabaseClient): EntryRepository = R2dbcEntryRepository(db)
    @Bean fun outboxRepository(db: DatabaseClient): OutboxRepository = R2dbcOutboxRepository(db)

    @Bean fun contentService(types: ContentTypeRepository, entries: EntryRepository, projects: ProjectRepository, outbox: OutboxRepository, gate: EntitlementsGate, db: DatabaseClient, clock: Clock) =
        ContentService(types, entries, projects, OutboxContentEvents(outbox), PlanContentLimits(gate, db), clock)

    // ---- IA (Amazon Bedrock)
    @Bean fun textModel(chatModel: ChatModel, @Value("\${stuvgraph.ai.chat-model}") modelId: String): TextModel =
        BedrockTextModel(ChatClient.create(chatModel), modelId)

    @Bean fun embedder(embeddingModel: EmbeddingModel, @Value("\${stuvgraph.ai.embedding-model}") modelId: String): Embedder = BedrockEmbedder(embeddingModel, modelId)

    @Bean fun aiLedger(db: DatabaseClient): AiLedger = R2dbcAiLedger(db)

    @Bean fun aiService(model: TextModel, ledger: AiLedger, gate: EntitlementsGate, content: ContentService, clock: Clock,
                        @Value("\${stuvgraph.ai.max-output-tokens:2000}") maxOut: Int) =
        AiService(model, ledger, gate, content, clock, AiLimits(maxOutputTokens = maxOut))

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
    @Bean fun webhookService(
        webhooks: WebhookRepository, deliveries: DeliveryRepository, cipher: SecretCipher, dispatcher: WebhookDispatcher,
        @Value("\${stuvgraph.webhooks.allow-private-targets:false}") allowPrivate: Boolean,
    ) = WebhookService(webhooks, deliveries, cipher, dispatcher, allowInternalTargets = allowPrivate)
    @Bean fun webhookScheduler(dispatcher: WebhookDispatcher) = WebhookScheduler(dispatcher)

    @Bean fun schedulers(relay: OutboxRelay, content: ContentService, ledger: AiLedger, usage: UsageReporter) = StuvgraphSchedulers(relay, content, ledger, usage)
}
