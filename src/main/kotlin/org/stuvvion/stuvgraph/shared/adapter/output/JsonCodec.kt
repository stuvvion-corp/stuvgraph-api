package org.stuvvion.stuvgraph.shared.adapter.output

import io.r2dbc.postgresql.codec.Json
import tools.jackson.core.type.TypeReference
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.KotlinModule

/** (De)serialización JSONB para los adaptadores R2DBC. Independiente del ObjectMapper web para que el formato en BD no cambie por configuración HTTP. */
object JsonCodec {
    val mapper: JsonMapper = JsonMapper.builder()
        .addModule(KotlinModule.Builder().build())
        .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .build()

    fun write(value: Any?): Json = Json.of(mapper.writeValueAsString(value))
    fun <T> read(json: Json?, type: TypeReference<T>): T? = json?.asString()?.let { mapper.readValue(it, type) }
    fun <T> read(text: String, type: TypeReference<T>): T = mapper.readValue(text, type)
}
