package org.stuvvion.stuvgraph.commerce.adapter.input.web

import java.util.UUID
import org.springframework.security.core.Authentication
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.stuvvion.stuvgraph.access.adapter.input.web.projectContext
import org.stuvvion.stuvgraph.commerce.application.CommerceService
import org.stuvvion.stuvgraph.content.adapter.input.web.Document
import org.stuvvion.stuvgraph.content.adapter.input.web.Resource

@RestController
@RequestMapping("/api/v1/commerce", produces = ["application/json", "application/vnd.api+json"])
class CommerceController(private val commerce: CommerceService) {

    /** Con `ids` devuelve solo esos productos, en ese orden (máximo 50); los que ya no están a la venta no aparecen. */
    @GetMapping("/products")
    suspend fun products(
        auth: Authentication, @RequestParam(required = false) query: String?, @RequestParam(required = false) ids: List<UUID>?, @RequestParam(defaultValue = "1") page: Int,
    ) = commerce.products(auth.projectContext(), query, ids.orEmpty(), page).let { found ->
        Document(found.items.map { Resource("product", it.id, it) }, mapOf("nextPage" to found.nextPage))
    }
}
