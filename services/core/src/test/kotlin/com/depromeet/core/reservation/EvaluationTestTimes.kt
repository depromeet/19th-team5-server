package com.depromeet.core.reservation

import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.RoomStatus
import java.time.Duration
import java.time.Instant

/** 실제 시계로 도는 통합 테스트가 한국 시각 자정 직후에도 같은 결과를 내도록 방 시작 시각을 만든다 */
object EvaluationTestTimes {
    /**
     * 면접이 이미 끝났고 평가 마감(끝난 날 23:59:59 KST)은 아직 오지 않은 방의 시작 시각.
     * 보통은 2분 전에 끝난 방이다. 한국 시각 00:00~00:02에는 종료가 전날로 넘어가지 않게 오늘 00:00에 끝난 방으로 맞춘다
     */
    fun startOfRoomEndedToday(now: Instant = Instant.now()): Instant {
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
