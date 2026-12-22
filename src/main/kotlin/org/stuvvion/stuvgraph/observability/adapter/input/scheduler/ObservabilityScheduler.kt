package org.stuvvion.stuvgraph.observability.adapter.input.scheduler

import jakarta.annotation.PreDestroy
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.observability.application.Prunable
import org.stuvvion.stuvgraph.observability.application.Retention
import org.stuvvion.stuvgraph.observability.application.WriteBuffer

class ObservabilityScheduler(private val buffers: List<WriteBuffer<*>>, private val retention: Retention, private val data: List<Prunable>) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${stuvgraph.observability.flush-delay-ms:2000}")
    fun flush() = runBlocking { buffers.forEach { b -> runCatching { b.flush() }.onFailure { log.warn("observability flush: {}", it.javaClass.simpleName) } } }

    /** Lo pendiente al apagar no se pierde en cada despliegue. */
    @PreDestroy fun close() { flush() }

    @Scheduled(cron = "\${stuvgraph.observability.prune-cron:0 0 9 * * *}", zone = "UTC")
    fun prune() = runBlocking { data.forEach { d -> runCatching { retention.prune(d) }.onFailure { log.warn("observability prune: {}", it.javaClass.simpleName) } } }
}
