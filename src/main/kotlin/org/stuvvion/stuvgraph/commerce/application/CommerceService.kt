package org.stuvvion.stuvgraph.commerce.application

import java.util.UUID
import org.stuvvion.stuvgraph.access.domain.Abilities
import org.stuvvion.stuvgraph.access.domain.ProjectContext
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.studio.application.SettingsService
import org.stuvvion.stuvgraph.studio.domain.CommerceSettings

data class CommerceProduct(
    val id: String, val slug: String, val name: String, val brand: String?, val currency: String,
    val priceCents: Long, val maxPriceCents: Long, val imageUrl: String?, val available: Boolean, val sku: String?,
)
data class CommerceProductPage(val items: List<CommerceProduct>, val nextPage: Int?)

/** Catálogo público de StuvCommerce con la clave de una tienda. */
interface CommerceCatalog {
    suspend fun search(storeKey: String, query: String?, page: Int): CommerceProductPage
    /** Los que siguen a la venta, en el orden pedido. */
    suspend fun byIds(storeKey: String, ids: List<UUID>): List<CommerceProduct>
}

/**
 * Productos de la tienda conectada al proyecto, para elegirlos dentro del contenido. Una entrada guarda solo el id del producto:
 * el nombre, el precio y las existencias se leen siempre de StuvCommerce.
 */
class CommerceService(private val settings: SettingsService, private val catalog: CommerceCatalog) {
    suspend fun products(ctx: ProjectContext, query: String?, ids: List<UUID>, page: Int): CommerceProductPage {
        ctx.require(Abilities.ENTRIES_READ)
        if (ids.size > MAX_IDS) throw InvalidInputException("too many ids", mapOf("ids" to "max $MAX_IDS"))
        val key = storeKey(ctx.projectId) ?: throw ConflictException("StuvCommerce is not connected to this project")
        if (ids.isNotEmpty()) return CommerceProductPage(catalog.byIds(key, ids.distinct()), null)
        return catalog.search(key, query?.trim()?.take(100)?.ifEmpty { null }, page.coerceIn(1, 1000))
    }

    private suspend fun storeKey(projectId: UUID): String? {
        if (settings.value(projectId, CommerceSettings.SECTION, CommerceSettings.ENABLED) != true) return null
        return (settings.value(projectId, CommerceSettings.SECTION, CommerceSettings.STORE_KEY) as? String)?.ifEmpty { null }
    }

    companion object { const val MAX_IDS = 50 }
}
