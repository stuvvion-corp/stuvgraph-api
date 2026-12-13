package org.stuvvion.stuvgraph.ai.adapter.output.bedrock

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.reactive.asFlow
import kotlinx.coroutines.withContext
import org.springframework.ai.chat.client.ChatClient
import org.springframework.ai.chat.model.ChatResponse
import org.springframework.ai.chat.prompt.ChatOptions
import org.springframework.ai.embedding.EmbeddingModel
import org.springframework.core.io.ByteArrayResource
import org.springframework.util.MimeType
import org.stuvvion.stuvgraph.ai.application.port.Embedder
import org.stuvvion.stuvgraph.ai.application.port.StreamChunk
import org.stuvvion.stuvgraph.ai.application.port.TextModel
import org.stuvvion.stuvgraph.ai.domain.TextRequest
import org.stuvvion.stuvgraph.ai.domain.TextResult
import org.stuvvion.stuvgraph.ai.domain.Usage

/**
 * Amazon Bedrock Converse vía Spring AI. Credenciales: cadena por defecto de AWS (rol IAM de la instancia en EC2);
 * nunca claves en configuración. El modelo (p. ej. un perfil de inferencia de Claude) se fija por variable de entorno.
 */
class BedrockTextModel(private val chat: ChatClient, override val modelId: String) : TextModel {

    private fun spec(r: TextRequest): ChatClient.ChatClientRequestSpec {
        val options = ChatOptions.builder().model(modelId).maxTokens(r.maxTokens).temperature(r.temperature)
        val s = chat.prompt().system(r.system).options(options)
        return if (r.image == null) s.user(r.user)
        else s.user { u -> u.text(r.user).media(MimeType.valueOf(r.image.mimeType), ByteArrayResource(r.image.bytes)) }
    }

    override suspend fun complete(request: TextRequest): TextResult = withContext(Dispatchers.IO) {
        val response: ChatResponse = spec(request).call().chatResponse() ?: error("empty response")
        val text = response.result?.output?.text.orEmpty()
        TextResult(text, usage(response), response.metadata?.model?.takeIf { it.isNotBlank() } ?: modelId)
    }

    override fun stream(request: TextRequest): Flow<StreamChunk> = flow {
        var last = Usage.ZERO
        spec(request).stream().chatResponse().asFlow().collect { r ->
            val u = usage(r)
            if (u.total > 0) last = u
            val text = r.result?.output?.text.orEmpty()
            if (text.isNotEmpty()) emit(StreamChunk(text))
        }
        emit(StreamChunk("", last))
    }

    private fun usage(r: ChatResponse): Usage {
        val u = r.metadata?.usage ?: return Usage.ZERO
        return Usage(u.promptTokens ?: 0, u.completionTokens ?: 0)
    }
}

/** Texto al modelo barato; las solicitudes con imagen (visión) al modelo de visión, que es más caro y va limitado. */
class RoutingTextModel(private val text: TextModel, private val vision: TextModel) : TextModel {
    override val modelId: String get() = text.modelId
    private fun pick(r: TextRequest) = if (r.image != null) vision else text
    override suspend fun complete(request: TextRequest) = pick(request).complete(request)
    override fun stream(request: TextRequest) = pick(request).stream(request)
}

/** Amazon Titan Text Embeddings V2 (1024 dimensiones) vía Spring AI. Cliente bloqueante → hilo de E/S. */
class BedrockEmbedder(private val model: EmbeddingModel, override val modelId: String, override val dimensions: Int = 1024) : Embedder {
    override suspend fun embed(text: String): FloatArray = withContext(Dispatchers.IO) {
        val v = model.embed(text)
        require(v.size == dimensions) { "embedding has ${v.size} dimensions, expected $dimensions" }
        v
    }
}
