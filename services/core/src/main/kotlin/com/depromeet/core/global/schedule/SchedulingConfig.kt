package com.depromeet.core.global.schedule

import com.depromeet.core.reservation.service.RoomCapacityService
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled

/**
 * 주기 작업. `room-capacity.enabled=false`면 켜지지 않는다(테스트는 서비스를 직접 부른다).
 * 서버가 여러 대여도 안전하다: 작업이 방 행을 잠그고 다시 확인하므로 같은 방이 두 번 처리되지 않는다.
 */
@Configuration
@EnableScheduling
@ConditionalOnProperty("room-capacity.enabled", havingValue = "true", matchIfMissing = true)
class RoomCapacityScheduler(
    private val roomCapacityService: RoomCapacityService,
) {
    @Scheduled(fixedDelayString = "\${room-capacity.interval:PT1M}", initialDelayString = "\${room-capacity.initial-delay:PT10S}")
    fun run() {
        val canceled = roomCapacityService.checkDueRooms()
        if (canceled > 0) log.info("인원 미달로 방 {}개를 취소했다", canceled)
    }

    private companion object {
        val log = LoggerFactory.getLogger(RoomCapacityScheduler::class.java)
    }
}
