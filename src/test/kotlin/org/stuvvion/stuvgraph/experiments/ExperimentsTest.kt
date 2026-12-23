package org.stuvvion.stuvgraph.experiments

import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest
import org.stuvvion.stuvgraph.content.application.CreateTypeCommand
import org.stuvvion.stuvgraph.content.application.SaveEntryCommand
import org.stuvvion.stuvgraph.content.application.port.PublishGate
import org.stuvvion.stuvgraph.content.domain.Entry
import org.stuvvion.stuvgraph.content.domain.FieldDefinition
import org.stuvvion.stuvgraph.content.domain.FieldType
import org.stuvvion.stuvgraph.experiments.application.ExperimentRepository
import org.stuvvion.stuvgraph.experiments.application.ExperimentService
import org.stuvvion.stuvgraph.experiments.domain.Experiment
import org.stuvvion.stuvgraph.experiments.domain.ExperimentDraft
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStats
import org.stuvvion.stuvgraph.experiments.domain.ExperimentStatus
import org.stuvvion.stuvgraph.experiments.domain.Goal
import org.stuvvion.stuvgraph.experiments.domain.GoalType
import org.stuvvion.stuvgraph.experiments.domain.Variant
import org.stuvvion.stuvgraph.experiments.domain.VariantCount
import org.stuvvion.stuvgraph.experiments.domain.VariantEvent
import org.stuvvion.stuvgraph.shared.domain.ConflictException
import org.stuvvion.stuvgraph.shared.domain.ForbiddenOperationException
import org.stuvvion.stuvgraph.shared.domain.InvalidInputException
import org.stuvvion.stuvgraph.support.World

class ExperimentsTest {
    private val original = Variant("original", "Original", 50)
    private val short = Variant("corto", "Título corto", 50, mapOf("es" to mapOf("title" to "Corto")))
    private val goal = Goal(GoalType.PATH, "/gracias")

    private class FakeExperiments(val w: World) : ExperimentRepository {
        val rows = linkedMapOf<UUID, Experiment>()
        override suspend fun list(projectId: UUID) = rows.values.toList()
        override suspend fun find(projectId: UUID, id: UUID) = rows[id]?.takeIf { it.projectId == projectId }
        override suspend fun running(projectId: UUID, entryId: UUID) = rows.values.firstOrNull { it.entryId == entryId && it.status == ExperimentStatus.RUNNING }
        override suspend fun insert(projectId: UUID, entryId: UUID, draft: ExperimentDraft, actor: String) =
            Experiment(UUID.randomUUID(), projectId, entryId, draft.name, ExperimentStatus.DRAFT, draft.variants, draft.goal, null, w.clock.now, null, null).also { rows[it.id] = it }
        override suspend fun update(projectId: UUID, id: UUID, draft: ExperimentDraft) = rows[id]?.takeIf { it.status == ExperimentStatus.DRAFT }?.copy(name = draft.name, variants = draft.variants)?.also { rows[id] = it }
        override suspend fun transition(projectId: UUID, id: UUID, from: ExperimentStatus, to: ExperimentStatus, winner: String?): Boolean {
            val e = rows[id]?.takeIf { it.status == from } ?: return false
            rows[id] = e.copy(status = to, winner = winner); return true
        }
        override suspend fun delete(projectId: UUID, id: UUID) = rows.remove(id) != null
        override suspend fun counts(id: UUID) = emptyMap<String, VariantCount>()
        override suspend fun count(events: List<VariantEvent>) = Unit
    }

    private val w = World()
    private var approval = false
    private val gate = object : PublishGate {
        override suspend fun requiresApproval(projectId: UUID) = approval
        override suspend fun check(entry: Entry) = Unit
    }
    private val service = ExperimentService(FakeExperiments(w), w.content, w.projects, gate)
    private suspend fun landing(): Entry {
        w.content.createType(w.ctx(), CreateTypeCommand("landing", "Landing", fields = listOf(FieldDefinition("title", type = FieldType.TEXT, required = true, localized = true), FieldDefinition("rating", type = FieldType.INTEGER))))
        return w.content.createEntry(w.ctx(), "landing", SaveEntryCommand("l", null, mapOf("title" to "Largo", "rating" to 5), null))
    }

    @Test fun `the winner becomes pending changes and nothing else is lost`() = runTest {
        val e = landing()
        val x = service.create(w.ctx(), e.id, ExperimentDraft("Título", listOf(original, short), goal)).experiment
        assertFailsWith<ConflictException> { service.start(w.ctx(), x.id) } // aún no está publicada
        w.content.publish(w.ctx(), e.id, null)
        approval = true
        assertFailsWith<ForbiddenOperationException> { service.start(w.ctx().copy(role = "EDITOR"), x.id) }
        service.start(w.ctx().copy(role = "ADMIN"), x.id)
        assertFailsWith<ConflictException> { service.update(w.ctx(), x.id, ExperimentDraft("Otro", listOf(original, short), goal)) }
        assertFailsWith<InvalidInputException> { service.stop(w.ctx(), x.id, "nadie") }
        assertEquals("corto", service.stop(w.ctx(), x.id, "corto").experiment.winner)
        val saved = w.entries.items[e.id]!!
        assertTrue(saved.hasPendingChanges)
        assertEquals(mapOf<String, Any?>("title" to "Corto", "rating" to 5), saved.data["es"])
        assertNull(service.runningFor(w.project.id, e.id))
    }

    @Test fun `variants follow the rules of the content type`() = runTest {
        val e = landing()
        suspend fun fails(field: String, vararg v: Variant, g: Goal = goal) =
            assertTrue(assertFailsWith<InvalidInputException> { service.create(w.ctx(), e.id, ExperimentDraft("x", v.toList(), g)) }.errors.keys.any { it.startsWith(field) }, field)
        fails("variants", original)
        fails("variants.0.values", short, original)
        fails("variants.1.values", original, original.copy(key = "b"))
        fails("variants.1.values.es.title", original, short.copy(values = mapOf("es" to mapOf("title" to ""))))
        fails("variants.1.values.es.rating", original, short.copy(values = mapOf("es" to mapOf("rating" to "mucho"))))
        fails("variants.1.values.en.rating", original, short.copy(values = mapOf("en" to mapOf("rating" to 1))))
        fails("variants.1.values.fr", original, short.copy(values = mapOf("fr" to mapOf("title" to "x"))))
        fails("goal.value", original, short, g = Goal(GoalType.PATH, "gracias?x"))
    }

    @Test fun `results compare every variant with the original`() {
        val variants = listOf(original, short)
        fun of(a: VariantCount, b: VariantCount) = ExperimentStats.results(variants, mapOf("original" to a, "corto" to b))
        val clear = of(VariantCount(1000, 100), VariantCount(1000, 150))
        assertEquals(0.5, clear[1].uplift!!, 1e-9)
        assertEquals(0.99925, clear[1].confidence!!, 1e-4) // z = 3,381
        assertEquals("corto", ExperimentStats.leader(clear))
        assertEquals("original", ExperimentStats.leader(of(VariantCount(1000, 150), VariantCount(1000, 100))))
        assertNull(ExperimentStats.leader(of(VariantCount(1000, 100), VariantCount(1000, 105)))) // puede ser azar
        assertNull(ExperimentStats.leader(of(VariantCount(50, 1), VariantCount(50, 40)))) // muy pocas visitas
        assertNull(of(VariantCount(0, 0), VariantCount(0, 0))[1].confidence)
    }
}
