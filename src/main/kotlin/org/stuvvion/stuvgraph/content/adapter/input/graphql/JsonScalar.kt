package org.stuvvion.stuvgraph.content.adapter.input.graphql

import graphql.GraphQLContext
import graphql.execution.CoercedVariables
import graphql.language.ArrayValue
import graphql.language.BooleanValue
import graphql.language.EnumValue
import graphql.language.FloatValue
import graphql.language.IntValue
import graphql.language.NullValue
import graphql.language.ObjectValue
import graphql.language.StringValue
import graphql.language.Value
import graphql.language.VariableReference
import graphql.schema.Coercing
import graphql.schema.CoercingParseLiteralException
import graphql.schema.GraphQLScalarType
import java.util.Locale

/** Escalar JSON (equivalente al `JSON` del esquema Lighthouse del CMS PHP). */
object JsonScalar {
    val INSTANCE: GraphQLScalarType = GraphQLScalarType.newScalar()
        .name("JSON").description("Valor JSON arbitrario")
        .coercing(object : Coercing<Any, Any> {
            override fun serialize(dataFetcherResult: Any, graphQLContext: GraphQLContext, locale: Locale): Any = dataFetcherResult
            override fun parseValue(input: Any, graphQLContext: GraphQLContext, locale: Locale): Any = input
            override fun parseLiteral(input: Value<*>, variables: CoercedVariables, graphQLContext: GraphQLContext, locale: Locale): Any =
                literal(input, variables) ?: throw CoercingParseLiteralException("null is not a JSON object here")
        }).build()

    private fun literal(v: Value<*>, vars: CoercedVariables): Any? = when (v) {
        is StringValue -> v.value
        is BooleanValue -> v.isValue
        is IntValue -> v.value.toLong()
        is FloatValue -> v.value.toDouble()
        is EnumValue -> v.name
        is NullValue -> null
        is ArrayValue -> v.values.map { literal(it, vars) }
        is ObjectValue -> v.objectFields.associate { it.name to literal(it.value, vars) }
        is VariableReference -> vars.get(v.name)
        else -> throw CoercingParseLiteralException("unsupported literal ${v.javaClass.simpleName}")
    }
}
