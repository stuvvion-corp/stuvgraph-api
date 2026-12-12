package org.stuvvion.stuvgraph.media.adapter.input.scheduler

import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.stuvvion.stuvgraph.media.application.MediaService

/** Borra cada hora las subidas reservadas que nunca se confirmaron (objeto en S3 y fila). */
class MediaScheduler(private val media: MediaService) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Scheduled(fixedDelayString = "\${stuvgraph.media.purge-delay-ms:3600000}", initialDelay = 600000)
    fun purge() = runBlocking { runCatching { media.purgeStalePending() }.onFailure { log.warn("media purge: {}", it.javaClass.simpleName) } }
}
