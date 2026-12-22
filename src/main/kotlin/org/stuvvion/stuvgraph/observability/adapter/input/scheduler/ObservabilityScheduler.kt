package org.stuvvion.stuvgraph.observability.adapter.input.scheduler

import jakarta.annotation.PreDestroy
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.observability.application.ObservabilityService
import org.stuvvion.stuvgraph.observability.application.RequestLogBuffer

class ObservabilityScheduler(private val buffer: RequestLogBuffer, private val service: ObservabilityService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${stuvgraph.observability.flush-delay-ms:2000}")
    fun flush() = runBlocking { runCatching { buffer.flush() }.onFailure { log.warn("request log flush: {}", it.javaClass.simpleName) } }

    /** Lo pendiente al apagar no se pierde en cada despliegue. */
    @PreDestroy fun close() { flush() }

    @Scheduled(cron = "\${stuvgraph.observability.prune-cron:0 0 9 * * *}", zone = "UTC")
    fun prune() = runBlocking { runCatching { service.prune() }.onFailure { log.warn("request log prune: {}", it.javaClass.simpleName) } }
}
