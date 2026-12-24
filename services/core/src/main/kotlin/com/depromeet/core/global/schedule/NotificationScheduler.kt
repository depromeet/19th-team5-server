package com.depromeet.core.global.schedule

import com.depromeet.core.notification.service.NotificationScheduleService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 시간 알림과 결과 도착 알림 생성 (ADR-0061). `notification.enabled=false`면 켜지지 않는다.
 * 서버가 여러 대여도 유니크 키로 한 번만 생긴다
 */
@Component
@ConditionalOnProperty("notification.enabled", havingValue = "true", matchIfMissing = true)
class NotificationScheduler(
    private val service: NotificationScheduleService,
) {
    @Scheduled(
        fixedDelayString = "\${notification.interval:PT1M}",
        initialDelayString = "\${notification.initial-delay:PT10S}",
        scheduler = SchedulingConfig.NOTIFICATION_SCHEDULER,
    )
    fun run() {
        val created = service.createTimed() + service.createResults()
        if (created > 0) log.info("알림 {}건을 만들었다", created)
    }

    private companion object {
        val log = LoggerFactory.getLogger(NotificationScheduler::class.java)
    }
}
