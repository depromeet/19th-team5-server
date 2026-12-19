package com.depromeet.core.global.schedule

import com.depromeet.core.reservation.service.DailyRoomGenerationService
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import java.time.Clock

/**
 * 하루 9개 방 자동 생성 (ADR-0049). `room-generation.enabled=false`면 켜지지 않는다.
 * 이미 만든 날은 건너뛰므로 자주 돌아도 된다. 서버를 늦게 켜도 다음 주기에 오늘 남은 슬롯과 내일 방을 만든다.
 */
@Component
@ConditionalOnProperty("room-generation.enabled", havingValue = "true", matchIfMissing = true)
class DailyRoomScheduler(
    private val generation: DailyRoomGenerationService,
    private val clock: Clock,
) {
    @Scheduled(fixedDelayString = "\${room-generation.interval:PT10M}", initialDelayString = "\${room-generation.initial-delay:PT5S}")
    fun run() {
        generation.ensureRooms(clock.instant())
    }
}
