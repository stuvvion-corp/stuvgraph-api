package org.stuvvion.stuvgraph.webhooks.adapter.input.scheduler

import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.webhooks.application.WebhookDispatcher

/** Reparte entregas pendientes. Seguro con varias réplicas: las filas se reservan con SKIP LOCKED. */
class WebhookScheduler(private val dispatcher: WebhookDispatcher) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${stuvgraph.webhooks.dispatch-delay-ms:2000}")
    fun dispatch() = runBlocking { runCatching { dispatcher.dispatchOnce() }.onFailure { log.warn("webhook dispatch: {}", it.javaClass.simpleName) } }
}
