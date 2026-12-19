package com.depromeet.core.reservation

import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.RoomStatus
import java.time.Duration
import java.time.Instant

/** 실제 시계로 도는 통합 테스트가 한국 시각 자정 전후에도 같은 결과를 내도록 방 시작 시각을 만든다 */
object EvaluationTestTimes {
    /** 하루가 끝나기 이 시간 안이면 자정을 넘길 때까지 기다린다. 마감(23:59:59)을 테스트 도중 넘기지 않기 위해서다 */
    private val MIDNIGHT_GUARD: Duration = Duration.ofSeconds(3)

    /**
     * 면접이 이미 끝났고 평가 마감(끝난 날 23:59:59 KST)은 아직 오지 않은 방의 시작 시각.
     * 보통은 2분 전에 끝난 방이다. 한국 시각 00:00~00:02에는 종료가 전날로 넘어가지 않게 오늘 00:00에 끝난 방으로 맞춘다.
     * 한국 시각 23:59:57 이후에 부르면 자정이 지날 때까지 최대 3초 기다린다
     */
    fun startOfRoomEndedToday(): Instant {
        var now = Instant.now()
        val nextDayStart =
            now
                .atZone(InterviewRoomPolicy.ZONE)
                .toLocalDate()
                .plusDays(1)
                .atStartOfDay(InterviewRoomPolicy.ZONE)
                .toInstant()
        if (now > nextDayStart.minus(MIDNIGHT_GUARD)) {
            Thread.sleep(Duration.between(now, nextDayStart).toMillis() + 50)
            now = Instant.now()
        }
        val dayStart =
            now
                .atZone(InterviewRoomPolicy.ZONE)
                .toLocalDate()
                .atStartOfDay(InterviewRoomPolicy.ZONE)
                .toInstant()
        val endedAt = maxOf(now.minus(Duration.ofMinutes(2)), dayStart)
        return endedAt.minus(RoomStatus.INTERVIEW_LENGTH)
    }
}
