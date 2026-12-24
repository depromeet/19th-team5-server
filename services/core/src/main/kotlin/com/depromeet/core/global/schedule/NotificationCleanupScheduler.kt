package com.depromeet.core.global.schedule

import com.depromeet.core.notification.service.NotificationScheduleService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** 30일 보관 기간이 지난 알림 정리 (정책 NTF-01). `notification-cleanup.enabled=false`면 켜지지 않는다 */
@Component
@ConditionalOnProperty("notification-cleanup.enabled", havingValue = "true", matchIfMissing = true)
class NotificationCleanupScheduler(
    private val service: NotificationScheduleService,
) {
    @Scheduled(
        fixedDelayString = "\${notification-cleanup.interval:PT1H}",
        initialDelayString = "\${notification-cleanup.initial-delay:PT10M}",
        scheduler = SchedulingConfig.NOTIFICATION_SCHEDULER,
    )
    fun run() {
        val deleted = service.deleteExpired()
        if (deleted > 0) log.info("30일 보관 만료 알림 {}건을 지웠다", deleted)
    }

    private companion object {
        val log = LoggerFactory.getLogger(NotificationCleanupScheduler::class.java)
    }
}
