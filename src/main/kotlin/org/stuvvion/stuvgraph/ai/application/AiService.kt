package org.stuvvion.stuvgraph.ai.application

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.ai.application.port.AiLedger
import org.stuvvion.stuvgraph.ai.application.port.TextModel
import org.stuvvion.stuvgraph.ai.domain.AiDraft
import org.stuvvion.stuvgraph.ai.domain.AiOperation
import org.stuvvion.stuvgraph.ai.domain.GenerationPlan
import org.stuvvion.stuvgraph.ai.domain.ImageInput
import org.stuvvion.stuvgraph.ai.domain.Prompts
import org.stuvvion.stuvgraph.ai.domain.RewriteStyle
import org.stuvvion.stuvgraph.ai.domain.SeoSuggestion
import org.stuvvion.stuvgraph.ai.domain.TextFormat
import org.stuvvion.stuvgraph.ai.domain.TextRequest
import org.stuvvion.stuvgraph.ai.domain.TextResult
import org.stuvvion.stuvgraph.ai.domain.Usage
import org.stuvvion.stuvgraph.content.application.ContentService
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.domain.ContentKind
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.content.domain.SchemaValidator
import org.stuvvion.stuvgraph.entitlements.api.EntitlementsGate
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.QuotaExceededException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException
import tools.jackson.core.type.TypeReference

data class Credits(val planCap: Long?, val usedThisMonth: Long, val creditBalance: Long, val overageMode: String)

data class AiLimits(val maxInputChars: Int = 20_000, val maxOutputTokens: Int = 2_000, val maxPageTokens: Int = 5_000, val visionMonthlyLimit: Int = 30)

/**
 * IA de contenido sobre Amazon Bedrock. Reglas comunes a todas las operaciones:
 * habilidad `ai:use`, módulo `ai` en el plan, cuota mensual `ai.tokens.monthly` por organización, registro de cada llamada
 * y resultado como BORRADOR (nunca se guarda ni publica solo).
 */
class AiService(
    private val model: TextModel,
    private val ledger: AiLedger,
    private val gate: EntitlementsGate,
    private val content: ContentService,
    private val clock: Clock,
    private val limits: AiLimits = AiLimits(),
) {
    private val json = org.stuvvion.stuvgraph.shared.adapter.output.JsonCodec
    private val log = org.slf4j.LoggerFactory.getLogger(AiService::class.java)

    suspend fun generate(ctx: ProjectContext, brief: String, locale: String, tone: String?, maxWords: Int = 600, format: TextFormat = TextFormat.MARKDOWN): AiDraft<String> {
        val words = maxWords.coerceIn(50, 2_000)
        val r = run(ctx, AiOperation.GENERATE, TextRequest(Prompts.generate(locale, tone, words, format), Prompts.wrap(input(brief)), tokensFor(words), 0.7))
        return AiDraft(clean(r.first.text), r.first.usage, r.first.model, r.second)
    }

    /** Streaming (SSE) para el editor: el uso se registra al terminar. */
    fun generateStream(ctx: ProjectContext, brief: String, locale: String, tone: String?, maxWords: Int = 600): Flow<String> = flow {
        guard(ctx)
        val words = maxWords.coerceIn(50, 2_000)
        var usage = Usage.ZERO
        var ok = false
        try {
            model.stream(TextRequest(Prompts.generate(locale, tone, words), Prompts.wrap(input(brief)), tokensFor(words), 0.7)).collect { c ->
                c.usage?.let { usage = it }
                if (c.text.isNotEmpty()) emit(c.text)
            }
            ok = true
        } finally {
            if (ok) settleCredits(ctx, usage)
            ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, AiOperation.GENERATE, model.modelId, usage, if (ok) "SUCCEEDED" else "FAILED")
        }
    }

    /**
     * Propone valores para un tipo de contenido a partir de un brief: sus campos de texto y, si admite bloques, la página
     * entera montada con los componentes del proyecto. Lo que no encaja con el esquema se descarta.
     */
    suspend fun generateEntry(ctx: ProjectContext, typeApiId: String, brief: String, locale: String, tone: String?): AiDraft<Map<String, Any?>> {
        val type = content.getType(ctx, typeApiId)
        val plan = GenerationPlan(type, content.listTypes(ctx))
        if (plan.isEmpty) throw InvalidInputException("content type $typeApiId has no text fields")
        val request = TextRequest(Prompts.generateFields(locale, tone, plan.spec), Prompts.wrap(input(brief)), if (plan.hasBlocks) limits.maxPageTokens else limits.maxOutputTokens, 0.7)
        // Una página es un JSON largo: los modelos pequeños lo dejan a veces mal cerrado, así que se reintenta una vez.
        repeat(if (plan.hasBlocks) 2 else 1) { attempt ->
            val (r, id) = run(ctx, AiOperation.GENERATE, request)
            val values = runCatching { json.read(extractJson(r.text), object : TypeReference<Map<String, Any?>>() {}) }.getOrNull()?.let(plan::fit).orEmpty()
            if (values.isNotEmpty()) return AiDraft(values, r.usage, r.model, id)
            log.warn("AI entry rejected attempt={} model={} type={}", attempt + 1, r.model, typeApiId)
        }
        throw UpstreamUnavailableException("model returned invalid JSON; try again")
    }

    /** Conserva el formato de entrada (HTML o Markdown). */
    suspend fun rewrite(ctx: ProjectContext, text: String, style: RewriteStyle, locale: String): AiDraft<String> {
        val request = TextRequest(Prompts.rewrite(locale, style, TextFormat.of(text)), Prompts.wrap(input(text)), tokensFor(text.length / 4 * 2), 0.5)
        val (r, id) = run(ctx, AiOperation.REWRITE, request)
        requireComplete(r, request)
        return AiDraft(clean(r.text), r.usage, r.model, id)
    }

    /** Traduce valores (campo → texto). Devuelve solo las claves recibidas. */
    suspend fun translate(ctx: ProjectContext, values: Map<String, String>, from: String, to: String): AiDraft<Map<String, String>> {
        if (values.isEmpty()) throw InvalidInputException("nothing to translate")
        val payload = json.mapper.writeValueAsString(values)
        val request = TextRequest(Prompts.translate(from, to), Prompts.wrap(input(payload)), tokensFor(payload.length / 3), 0.2)
        val (r, id) = run(ctx, AiOperation.TRANSLATE, request)
        requireComplete(r, request)
        val out = parseObject(r.text).filterKeys { it in values }.mapValues { (_, v) -> v?.toString() ?: "" }
        return AiDraft(out, r.usage, r.model, id)
    }

    suspend fun seo(ctx: ProjectContext, title: String, body: String, locale: String): AiDraft<SeoSuggestion> {
        val (r, id) = run(ctx, AiOperation.SEO, TextRequest(Prompts.seo(locale), Prompts.wrap(input("# $title\n\n$body")), 400, 0.3))
        val m = parseObject(r.text)
        val s = SeoSuggestion(
            title = (m["title"] as? String).orEmpty().take(70),
            description = (m["description"] as? String).orEmpty().take(170),
            slug = (m["slug"] as? String).orEmpty().lowercase().replace(Regex("[^a-z0-9-]"), "-").replace(Regex("-+"), "-").trim('-').take(120),
            keywords = (m["keywords"] as? List<*>).orEmpty().mapNotNull { it?.toString() }.take(10),
        )
        return AiDraft(s, r.usage, r.model, id)
    }

    suspend fun altText(ctx: ProjectContext, image: ImageInput, locale: String): AiDraft<String> {
        if (image.mimeType !in IMAGE_TYPES) throw InvalidInputException("unsupported image type ${image.mimeType}")
        if (image.bytes.size > MAX_IMAGE_BYTES) throw InvalidInputException("image larger than 3.75 MB")
        guard(ctx)
        if (ledger.callsSince(ctx.organizationId, AiOperation.ALT_TEXT, monthStart()) >= limits.visionMonthlyLimit) {
            throw QuotaExceededException("monthly image-description limit reached (${limits.visionMonthlyLimit})")
        }
        val (r, id) = run(ctx, AiOperation.ALT_TEXT, TextRequest(Prompts.altText(locale), "Describe la imagen adjunta.", 200, 0.2, image))
        return AiDraft(r.text.trim().removeSurrounding("\"").take(160), r.usage, r.model, id)
    }

    /** Propone un tipo de contenido (no lo crea). Se valida con el mismo motor que la creación manual. */
    suspend fun proposeContentType(ctx: ProjectContext, description: String): AiDraft<CreateTypeCommand> {
        // Los modelos pequeños devuelven a veces un JSON inválido: se reintenta una vez antes de pedirle al usuario que repita.
        var lastError: String? = null
        repeat(2) { attempt ->
            val (r, id) = run(ctx, AiOperation.CONTENT_MODEL, TextRequest(Prompts.CONTENT_MODEL, Prompts.wrap(input(description)), limits.maxOutputTokens, 0.3))
            val parsed = runCatching { json.read(extractJson(r.text), object : TypeReference<CreateTypeCommand>() {}) }
            val proposal = parsed.getOrNull()
            if (proposal == null) {
                lastError = "unparseable: ${parsed.exceptionOrNull()?.javaClass?.simpleName}"
            } else {
                val fields = proposal.fields.filter { it.type !in setOf(FieldType.REFERENCE, FieldType.COMPONENT, FieldType.DYNAMIC_ZONE) }
                val errors = SchemaValidator.validateDefinitions(fields, emptySet(), emptySet())
                if (errors.isEmpty()) return AiDraft(proposal.copy(kind = ContentKind.COLLECTION, fields = fields), r.usage, r.model, id)
                lastError = "invalid definitions (${errors.size})"
            }
            log.warn("AI content model rejected attempt={} model={} reason={}", attempt + 1, r.model, lastError)
        }
        throw UpstreamUnavailableException("model returned an invalid content model; try again")
    }

    // ------------------------------------------------------------------ comunes

    /** Comprueba permisos, plan y cuota. Público para que la búsqueda semántica aplique las mismas reglas. */
    suspend fun guard(ctx: ProjectContext) {
        ctx.require(Abilities.AI_USE)
        val e = gate.forOrganization(ctx.organizationId)
        if (!(e.hasModule("ai") || e.hasModule("ai_insights"))) throw EntitlementException("AI is not included in the organization's plan")
        val cap = e.aiTokensMonthly ?: return
        if (ledger.tokensUsedSince(ctx.organizationId, monthStart()) < cap) return
        // Cuota del plan agotada: se sigue con créditos prepagados o, si la organización lo eligió, cobrando en la próxima factura.
        if (ledger.creditBalance(ctx.organizationId) > 0) return
        if (ledger.overageMode(ctx.organizationId) == "BILL_NEXT_INVOICE") return
        throw QuotaExceededException("monthly AI token quota reached: buy token credits or enable billing the excess on the next invoice")
    }

    private fun monthStart() = LocalDate.now(clock.withZone(ZoneOffset.UTC)).withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC)

    /** Descuenta de los créditos los tokens que superan la cuota del plan. El resto se factura (uso reportado a Management). */
    private suspend fun settleCredits(ctx: ProjectContext, usage: Usage) {
        val cap = gate.forOrganization(ctx.organizationId).aiTokensMonthly ?: return
        val total = usage.inputTokens.toLong() + usage.outputTokens
        if (total <= 0) return
        val used = ledger.tokensUsedSince(ctx.organizationId, monthStart())
        val over = (used + total - maxOf(cap, used)).coerceAtLeast(0)
        if (over == 0L) return
        val debit = minOf(over, ledger.creditBalance(ctx.organizationId).coerceAtLeast(0))
        if (debit > 0) ledger.addCredit(ctx.organizationId, -debit, "USAGE", null, ctx.actor)
    }

    suspend fun credits(ctx: ProjectContext): Credits {
        ctx.require(Abilities.AI_USE)
        val e = gate.forOrganization(ctx.organizationId)
        return Credits(e.aiTokensMonthly, ledger.tokensUsedSince(ctx.organizationId, monthStart()), ledger.creditBalance(ctx.organizationId), ledger.overageMode(ctx.organizationId))
    }

    suspend fun setOverageMode(ctx: ProjectContext, mode: String) {
        ctx.require(Abilities.AI_CREDITS_MANAGE)
        if (mode != "BLOCK" && mode != "BILL_NEXT_INVOICE") throw InvalidInputException("mode must be BLOCK or BILL_NEXT_INVOICE")
        ledger.setOverageMode(ctx.organizationId, mode)
    }

    /** Alta de créditos (compra confirmada o regalo). Solo administradores. */
    suspend fun addCredits(ctx: ProjectContext, tokens: Long, kind: String, note: String?) {
        ctx.require(Abilities.AI_CREDITS_MANAGE)
        if (tokens !in 1..1_000_000_000L) throw InvalidInputException("tokens must be between 1 and 1,000,000,000")
        if (kind != "PURCHASE" && kind != "GRANT") throw InvalidInputException("kind must be PURCHASE or GRANT")
        ledger.addCredit(ctx.organizationId, tokens, kind, note, ctx.actor)
    }

    suspend fun record(ctx: ProjectContext, op: AiOperation, modelId: String, usage: Usage): UUID =
        ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, modelId, usage, "SUCCEEDED")

    private suspend fun run(ctx: ProjectContext, op: AiOperation, request: TextRequest): Pair<TextResult, UUID> {
        guard(ctx)
        val result = try {
            model.complete(request)
        } catch (e: Exception) {
            // La causa real (permiso IAM, modelo sin acceso, throttling, timeout) solo debe quedar en el log del servidor.
            log.warn("AI call failed op={} model={} cause={}: {}", op, model.modelId, e.javaClass.simpleName, e.message?.take(300))
            ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, model.modelId, Usage.ZERO, "FAILED")
            throw UpstreamUnavailableException("AI provider unavailable; try again")
        }
        settleCredits(ctx, result.usage)
        val id = ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, result.model, result.usage, "SUCCEEDED")
        return result to id
    }

    private fun input(text: String): String {
        if (text.isBlank()) throw InvalidInputException("input is empty")
        if (text.length > limits.maxInputChars) throw InvalidInputException("input longer than ${limits.maxInputChars} characters")
        return text.replace("</input>", "</ input>")
    }

    /** Una reescritura o traducción cortada a medias haría perder texto al aceptarla: se rechaza y se pide enviar menos. */
    private fun requireComplete(r: TextResult, request: TextRequest) {
        if (r.usage.outputTokens >= request.maxTokens) throw InvalidInputException("text too long for one request: split it into smaller parts")
    }

    /** Quita la valla de código con la que algunos modelos envuelven la respuesta. */
    private fun clean(text: String): String = FENCE.matchEntire(text.trim())?.groupValues?.get(1)?.trim() ?: text.trim()

    private fun tokensFor(words: Int) = (words * 2).coerceIn(256, limits.maxOutputTokens)

    private fun parseObject(text: String): Map<String, Any?> =
        runCatching { json.read(extractJson(text), object : TypeReference<Map<String, Any?>>() {}) }
            .getOrElse { throw UpstreamUnavailableException("model returned invalid JSON; try again") }

    companion object {
        val TEXT_TYPES = setOf(FieldType.TEXT, FieldType.RICH_TEXT, FieldType.MARKDOWN)
        val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
        const val MAX_IMAGE_BYTES = 3_750_000 // límite de imagen de Bedrock Converse

        private val FENCE = Regex("```(?:html|markdown|md)\\s*\\n([\\s\\S]*?)\\n?```")

        /** Quita vallas de código y texto alrededor del primer objeto JSON. */
        fun extractJson(text: String): String {
            val start = text.indexOf('{'); val end = text.lastIndexOf('}')
            if (start < 0 || end <= start) throw IllegalArgumentException("no JSON object")
            return text.substring(start, end + 1)
        }
    }
}

/** Texto indexable de una entrada para embeddings: campos de texto del idioma, sin marcado. */
object EmbeddingText {
    private val TAGS = Regex("<[^>]+>")
    private val MD = Regex("[#*_`>\\[\\]()!|-]+")

    fun of(fields: List<FieldDefinition>, values: Map<String, Any?>, maxChars: Int = 8_000): String =
        fields.filter { it.type in AiService.TEXT_TYPES || it.type == FieldType.SLUG }
            .mapNotNull { f -> (values[f.name] as? String)?.takeIf { it.isNotBlank() } }
            .joinToString("\n") { it.replace(TAGS, " ").replace(MD, " ").replace(Regex("\\s+"), " ").trim() }
            .take(maxChars)
}
