package org.stuvvion.stuvgraph.shared.domain

/** Errores de negocio. El adaptador web/GraphQL los traduce (nunca se filtran trazas ni detalles internos). */
sealed class StuvgraphException(message: String) : RuntimeException(message)

/** También se usa para recursos de otro proyecto: 404 uniforme, nunca 403 (no se revela que existen). */
class NotFoundException(message: String) : StuvgraphException(message)
class ConflictException(message: String) : StuvgraphException(message)
class InvalidInputException(message: String, val errors: Map<String, String> = emptyMap()) : StuvgraphException(message)
class ForbiddenOperationException(message: String) : StuvgraphException(message)
/** El plan de la organización (Management) no cubre la operación. */
class EntitlementException(message: String) : StuvgraphException(message)
/** Cuota mensual agotada con `hard_cap`. */
class QuotaExceededException(message: String) : StuvgraphException(message)
/** Un proveedor externo (Bedrock, Management) no respondió. */
class UpstreamUnavailableException(message: String) : StuvgraphException(message)
