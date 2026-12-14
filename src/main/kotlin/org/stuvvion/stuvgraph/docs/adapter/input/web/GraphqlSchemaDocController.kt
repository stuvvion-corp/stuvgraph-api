package org.stuvvion.stuvgraph.docs.adapter.input.web

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.core.io.ClassPathResource
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/**
 * Publica el esquema GraphQL (SDL) como texto de solo lectura, sin activar la introspección.
 * Solo existe si `API_DOCS_ENABLED=true`.
 */
@RestController
@ConditionalOnProperty(prefix = "stuvgraph.docs", name = ["enabled"], havingValue = "true")
class GraphqlSchemaDocController {
    private val schema: String by lazy {
        ClassPathResource("graphql/schema.graphqls").inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    @GetMapping("/docs/graphql/schema.graphqls")
    fun schema(): ResponseEntity<String> =
        ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN).body(schema)
}
