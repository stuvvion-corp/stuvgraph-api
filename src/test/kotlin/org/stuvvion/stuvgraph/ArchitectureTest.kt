package org.stuvvion.stuvgraph

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import kotlin.test.Test

class ArchitectureTest {
    private val classes = ClassFileImporter().withImportOption(ImportOption.DoNotIncludeTests()).importPackages("org.stuvvion.stuvgraph")

    @Test fun `domain is pure`() = noClasses().that().resideInAPackage("..domain..")
        .should().dependOnClassesThat().resideInAnyPackage("org.springframework..", "..adapter..", "..application..", "io.r2dbc..")
        .check(classes)

    @Test fun `application does not depend on adapters or web`() = noClasses().that().resideInAPackage("..application..")
        .and().resideOutsideOfPackage("..entitlements.application..") // PlanContentLimits cuenta filas con DatabaseClient (adaptador ligero)
        .should().dependOnClassesThat().resideInAnyPackage("..adapter.input..", "org.springframework.web..", "org.springframework.r2dbc..", "org.springframework.ai..")
        .check(classes)

    @Test fun `only bedrock adapters touch Spring AI`() = noClasses().that().resideOutsideOfPackages("..ai.adapter.output.bedrock..", "..config..")
        .should().dependOnClassesThat().resideInAPackage("org.springframework.ai..")
        .check(classes)
}
