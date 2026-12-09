package com.depromeet.core.reservation.service

import com.depromeet.core.reservation.domain.ActivityLevel
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import java.time.Clock

/** 한 회원의 면접 횟수와 그 횟수로 계산한 활동 레벨 */
data class ActivitySummary(
    val interviewCount: Int,
    val level: ActivityLevel,
)

/**
 * 활동 레벨 계산 (정책 ONB-11, docs/design/activity-level.md).
 *
 * 면접 횟수 = 끝난 방(시작 + 30분이 지남)의 취소·노쇼가 아닌 예약 수. 면접자·면접관 역할은 구분하지 않는다.
 * 입장 확정(`ATTENDED`) 계약이 생기기 전이라 `RESERVED`도 센다. 계약이 생기면 [COUNTED]만 `ATTENDED`로 좁힌다.
 */
@Service
class ActivityService(
    private val reservationRepository: ReservationRepository,
    private val clock: Clock,
) {
    fun of(memberId: Long): ActivitySummary = ofAll(listOf(memberId)).getValue(memberId)

    /** 여러 회원을 한 쿼리로 계산한다. 면접 기록이 없는 회원도 횟수 0으로 들어 있다 */
    fun ofAll(memberIds: Collection<Long>): Map<Long, ActivitySummary> {
        if (memberIds.isEmpty()) return emptyMap()
        val startedBefore = clock.instant() - RoomStatus.INTERVIEW_LENGTH
        val counts =
            reservationRepository.countEndedInterviews(memberIds, COUNTED, startedBefore).associate { it.memberId to it.count.toInt() }
        return memberIds.associateWith {
            val count = counts[it] ?: 0
            ActivitySummary(count, ActivityLevel.of(count))
        }
    }

    private companion object {
        val COUNTED = listOf(ReservationStatus.RESERVED, ReservationStatus.ATTENDED)
    }
}
