package org.stuvvion.stuvgraph.ai.adapter.input.scheduler

import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.DisposableBean
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.ai.application.AiBatchService

/**
 * Trabajos de IA en segundo plano. Cada entrada puede tardar un minuto, así que corre fuera del hilo del planificador:
 * las publicaciones programadas y los webhooks no esperan. Una tanda a la vez por réplica.
 */
class AiJobScheduler(private val batch: AiBatchService) : DisposableBean {
    private val log = LoggerFactory.getLogger(javaClass)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val busy = AtomicBoolean(false)

    @Scheduled(fixedDelayString = "\${stuvgraph.ai.jobs-delay-ms:5000}")
    fun run() {
        if (!busy.compareAndSet(false, true)) return
        scope.launch {
            try { while (batch.processNext() > 0) Unit } catch (e: Exception) { log.warn("AI jobs: {}", e.javaClass.simpleName) } finally { busy.set(false) }
        }
    }

    override fun destroy() = scope.cancel()
}
