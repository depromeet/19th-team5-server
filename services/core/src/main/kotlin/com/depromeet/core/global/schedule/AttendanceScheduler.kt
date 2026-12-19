package com.depromeet.core.global.schedule

import com.depromeet.core.reservation.service.InterviewLifecycleService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/**
 * 노쇼 판정 시각이 지난 방의 미출석자를 확정한다 (INT-01, INT-04). `attendance-check.enabled=false`면 켜지지 않는다.
 * 서버가 여러 대여도 안전하다: 작업이 방 행을 잠그고 다시 확인한다.
 */
@Component
@ConditionalOnProperty("attendance-check.enabled", havingValue = "true", matchIfMissing = true)
class AttendanceScheduler(
    private val lifecycleService: InterviewLifecycleService,
) {
    @Scheduled(fixedDelayString = "\${attendance-check.interval:PT1M}", initialDelayString = "\${attendance-check.initial-delay:PT20S}")
    fun run() {
        val closed = lifecycleService.closeDueRooms()
        if (closed > 0) log.info("방 {}개의 노쇼를 확정했다", closed)
    }

    private companion object {
        val log = LoggerFactory.getLogger(AttendanceScheduler::class.java)
    }
}
