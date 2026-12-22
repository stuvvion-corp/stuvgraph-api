package org.stuvvion.stuvgraph.content.adapter.input.graphql

import graphql.GraphQLError
import graphql.GraphqlErrorBuilder
import graphql.analysis.MaxQueryComplexityInstrumentation
import graphql.analysis.MaxQueryDepthInstrumentation
import graphql.schema.DataFetchingEnvironment
import jakarta.validation.ConstraintViolationException
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.graphql.execution.DataFetcherExceptionResolverAdapter
import org.springframework.graphql.execution.ErrorType
import org.springframework.graphql.execution.RuntimeWiringConfigurer
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.EntitlementException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.shared.domain.NotFoundException
import org.stuvvion.stuvgraph.shared.domain.QuotaExceededException
import org.stuvvion.stuvgraph.shared.domain.UpstreamUnavailableException

@Configuration
class GraphqlConfig {
    @Bean fun jsonScalar() = RuntimeWiringConfigurer { it.scalar(JsonScalar.INSTANCE) }

    /** Mismos límites anti-abuso que el CMS PHP (Lighthouse): profundidad 12, complejidad 200. */
    @Bean fun maxDepth() = MaxQueryDepthInstrumentation(12)
    @Bean fun maxComplexity() = MaxQueryComplexityInstrumentation(200)

    /** Errores de negocio → error GraphQL con `extensions.code` igual al `code` de REST; lo inesperado no filtra detalles. */
    @Bean
    fun errors() = object : DataFetcherExceptionResolverAdapter() {
        override fun resolveToSingleError(ex: Throwable, env: DataFetchingEnvironment): GraphQLError? {
            val (type, code) = when (ex) {
                is NotFoundException -> ErrorType.NOT_FOUND to "not_found"
                is ForbiddenOperationException -> ErrorType.FORBIDDEN to "forbidden"
                is InvalidInputException -> ErrorType.BAD_REQUEST to "validation_failed"
                is ConflictException -> ErrorType.BAD_REQUEST to "conflict"
                is EntitlementException -> ErrorType.FORBIDDEN to "plan_required"
                is QuotaExceededException -> ErrorType.FORBIDDEN to "quota_exceeded"
                is UpstreamUnavailableException -> ErrorType.INTERNAL_ERROR to "upstream_unavailable"
                is ConstraintViolationException -> ErrorType.BAD_REQUEST to "validation_failed"
                else -> return null
            }
            val ext = mutableMapOf<String, Any>("code" to code)
            if (ex is InvalidInputException && ex.errors.isNotEmpty()) ext["errors"] = ex.errors
            if (ex is ConstraintViolationException) {
                ext["errors"] = ex.constraintViolations.associate { it.propertyPath.toString().substringAfter("input.") to it.message }
                return GraphqlErrorBuilder.newError(env).errorType(type).message("validation failed").extensions(ext).build()
            }
            return GraphqlErrorBuilder.newError(env).errorType(type).message(ex.message ?: code).extensions(ext).build()
        }
    }
}
