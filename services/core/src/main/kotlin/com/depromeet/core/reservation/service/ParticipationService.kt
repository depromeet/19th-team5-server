package com.depromeet.core.reservation.service

import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import java.time.Clock

/** 한 회원의 면접자 참여 횟수와 면접관 참여 횟수 */
data class ParticipationCounts(
    val interviewee: Int,
    val interviewer: Int,
)

/**
 * 면접자·면접관 참여 횟수 계산 (정책 MEM-07, MEM-08, docs/design/participation-count.md).
 *
 * 참여 횟수 = 끝난 방(시작 + 50분이 지남)의 취소·노쇼가 아닌 예약 수를 예약한 역할별로 센다. 활동 레벨은 폐지했다.
 * 입장 확정(`ATTENDED`) 계약이 생기기 전이라 `RESERVED`도 센다. 계약이 생기면 [COUNTED]만 `ATTENDED`로 좁힌다.
 * 5분 이상 중도 이탈(INT-11)을 빼는 것도 그 계약이 있어야 한다. 지금은 예약 상태로 구분할 수 없어 세지 않는다.
 */
@Service
class ParticipationService(
    private val reservationRepository: ReservationRepository,
    private val clock: Clock,
) {
    fun of(memberId: Long): ParticipationCounts = ofAll(listOf(memberId)).getValue(memberId)

    /** 여러 회원을 한 쿼리로 계산한다. 면접 기록이 없는 회원과 역할도 횟수 0으로 들어 있다 */
    fun ofAll(memberIds: Collection<Long>): Map<Long, ParticipationCounts> {
        if (memberIds.isEmpty()) return emptyMap()
        val startedBefore = clock.instant() - RoomStatus.SLOT_LENGTH
        val byMember = reservationRepository.countEndedInterviews(memberIds, COUNTED, startedBefore).groupBy { it.memberId }
        return memberIds.associateWith { memberId ->
            val byRole = byMember[memberId].orEmpty().associate { it.role to it.count.toInt() }
            ParticipationCounts(
                interviewee = byRole[ReservationRole.INTERVIEWEE] ?: 0,
                interviewer = byRole[ReservationRole.INTERVIEWER] ?: 0,
            )
        }
    }

    private companion object {
        val COUNTED = listOf(ReservationStatus.RESERVED, ReservationStatus.ATTENDED)
    }
}
