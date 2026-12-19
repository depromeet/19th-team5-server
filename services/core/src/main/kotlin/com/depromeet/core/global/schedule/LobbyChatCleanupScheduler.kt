package com.depromeet.core.global.schedule

import com.depromeet.core.lobby.service.LobbyChatService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** 30일 보관 기간이 지난 로비 월드 채팅 정리 (docs/design/lobby.md, 정책 LOB-06). `lobby-chat-cleanup.enabled=false`면 켜지지 않는다 */
@Component
@ConditionalOnProperty("lobby-chat-cleanup.enabled", havingValue = "true", matchIfMissing = true)
class LobbyChatCleanupScheduler(
    private val service: LobbyChatService,
) {
    @Scheduled(
        fixedDelayString = "\${lobby-chat-cleanup.interval:PT1H}",
        initialDelayString = "\${lobby-chat-cleanup.initial-delay:PT10M}",
    )
    fun run() {
        val deleted = service.deleteExpired()
        if (deleted > 0) log.info("30일 보관 만료 로비 월드 채팅 {}건을 지웠다", deleted)
    }

    private companion object {
        val log = LoggerFactory.getLogger(LobbyChatCleanupScheduler::class.java)
    }
}
