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
import org.stuvvion.stuvgraph.ai.domain.ImageInput
import org.stuvvion.stuvgraph.ai.domain.Prompts
import org.stuvvion.stuvgraph.ai.domain.RewriteStyle
import org.stuvvion.stuvgraph.ai.domain.SeoSuggestion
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

data class AiLimits(val maxInputChars: Int = 20_000, val maxOutputTokens: Int = 2_000)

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

    suspend fun generate(ctx: ProjectContext, brief: String, locale: String, tone: String?, maxWords: Int = 600): AiDraft<String> {
        val words = maxWords.coerceIn(50, 2_000)
        val r = run(ctx, AiOperation.GENERATE, TextRequest(Prompts.generate(locale, tone, words), Prompts.wrap(input(brief)), tokensFor(words), 0.7))
        return AiDraft(r.first.text.trim(), r.first.usage, r.first.model, r.second)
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
            ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, AiOperation.GENERATE, model.modelId, usage, if (ok) "SUCCEEDED" else "FAILED")
        }
    }

    /** Propone valores para los campos de texto de un tipo de contenido a partir de un brief. */
    suspend fun generateEntry(ctx: ProjectContext, typeApiId: String, brief: String, locale: String, tone: String?): AiDraft<Map<String, Any?>> {
        val type = content.getType(ctx, typeApiId)
        val writable = type.fields.filter { it.type in TEXT_TYPES || it.type == FieldType.ENUM }
        if (writable.isEmpty()) throw InvalidInputException("content type $typeApiId has no text fields")
        val spec = writable.joinToString("; ") { f ->
            val extra = when {
                f.type == FieldType.ENUM -> " (uno de ${f.validation?.options})"
                f.validation?.maxLength != null -> " (máx. ${f.validation.maxLength} caracteres)"
                else -> ""
            }
            "\"${f.name}\": ${f.type.name.lowercase()} — ${f.label}$extra"
        }
        val (r, id) = run(ctx, AiOperation.GENERATE, TextRequest(Prompts.generateFields(locale, tone, spec), Prompts.wrap(input(brief)), limits.maxOutputTokens, 0.7))
        val values = parseObject(r.text).filterKeys { k -> writable.any { it.name == k } }
        return AiDraft(values, r.usage, r.model, id)
    }

    suspend fun rewrite(ctx: ProjectContext, text: String, style: RewriteStyle, locale: String): AiDraft<String> {
        val (r, id) = run(ctx, AiOperation.REWRITE, TextRequest(Prompts.rewrite(locale, style), Prompts.wrap(input(text)), tokensFor(text.length / 4 * 2), 0.5))
        return AiDraft(r.text.trim(), r.usage, r.model, id)
    }

    /** Traduce valores (campo → texto). Devuelve solo las claves recibidas. */
    suspend fun translate(ctx: ProjectContext, values: Map<String, String>, from: String, to: String): AiDraft<Map<String, String>> {
        if (values.isEmpty()) throw InvalidInputException("nothing to translate")
        val payload = json.mapper.writeValueAsString(values)
        val (r, id) = run(ctx, AiOperation.TRANSLATE, TextRequest(Prompts.translate(from, to), Prompts.wrap(input(payload)), tokensFor(payload.length / 3), 0.2))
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
        val (r, id) = run(ctx, AiOperation.ALT_TEXT, TextRequest(Prompts.altText(locale), "Describe la imagen adjunta.", 200, 0.2, image))
        return AiDraft(r.text.trim().removeSurrounding("\"").take(160), r.usage, r.model, id)
    }

    /** Propone un tipo de contenido (no lo crea). Se valida con el mismo motor que la creación manual. */
    suspend fun proposeContentType(ctx: ProjectContext, description: String): AiDraft<CreateTypeCommand> {
        val (r, id) = run(ctx, AiOperation.CONTENT_MODEL, TextRequest(Prompts.CONTENT_MODEL, Prompts.wrap(input(description)), limits.maxOutputTokens, 0.3))
        val proposal = runCatching { json.read(extractJson(r.text), object : TypeReference<CreateTypeCommand>() {}) }
            .getOrElse { throw UpstreamUnavailableException("model returned an invalid content model; try again") }
        val fields = proposal.fields.filter { it.type !in setOf(FieldType.REFERENCE, FieldType.COMPONENT, FieldType.DYNAMIC_ZONE) }
        val errors = SchemaValidator.validateDefinitions(fields, emptySet(), emptySet())
        if (errors.isNotEmpty()) throw UpstreamUnavailableException("model returned an invalid content model; try again")
        return AiDraft(proposal.copy(kind = ContentKind.COLLECTION, fields = fields), r.usage, r.model, id)
    }

    // ------------------------------------------------------------------ comunes

    /** Comprueba permisos, plan y cuota. Público para que la búsqueda semántica aplique las mismas reglas. */
    suspend fun guard(ctx: ProjectContext) {
        ctx.require(Abilities.AI_USE)
        val e = gate.forOrganization(ctx.organizationId)
        if (!e.hasModule("ai")) throw EntitlementException("AI is not included in the organization's plan")
        val cap = e.aiTokensMonthly ?: return
        val monthStart = LocalDate.now(clock.withZone(ZoneOffset.UTC)).withDayOfMonth(1).atStartOfDay().toInstant(ZoneOffset.UTC)
        if (ledger.tokensUsedSince(ctx.organizationId, monthStart) >= cap) throw QuotaExceededException("monthly AI token quota reached")
    }

    suspend fun record(ctx: ProjectContext, op: AiOperation, modelId: String, usage: Usage): UUID =
        ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, modelId, usage, "SUCCEEDED")

    private suspend fun run(ctx: ProjectContext, op: AiOperation, request: TextRequest): Pair<TextResult, UUID> {
        guard(ctx)
        val result = try {
            model.complete(request)
        } catch (e: Exception) {
            ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, model.modelId, Usage.ZERO, "FAILED")
            throw UpstreamUnavailableException("AI provider unavailable; try again")
        }
        val id = ledger.record(ctx.projectId, ctx.organizationId, ctx.actor, op, result.model, result.usage, "SUCCEEDED")
        return result to id
    }

    private fun input(text: String): String {
        if (text.isBlank()) throw InvalidInputException("input is empty")
        if (text.length > limits.maxInputChars) throw InvalidInputException("input longer than ${limits.maxInputChars} characters")
        return text.replace("</input>", "</ input>")
    }

    private fun tokensFor(words: Int) = (words * 2).coerceIn(256, limits.maxOutputTokens)

    private fun parseObject(text: String): Map<String, Any?> =
        runCatching { json.read(extractJson(text), object : TypeReference<Map<String, Any?>>() {}) }
            .getOrElse { throw UpstreamUnavailableException("model returned invalid JSON; try again") }

    companion object {
        val TEXT_TYPES = setOf(FieldType.TEXT, FieldType.RICH_TEXT, FieldType.MARKDOWN)
        val IMAGE_TYPES = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
        const val MAX_IMAGE_BYTES = 3_750_000 // límite de imagen de Bedrock Converse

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
