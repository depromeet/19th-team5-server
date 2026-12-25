package com.depromeet.core.interview.service

import com.depromeet.core.member.domain.Avatar
import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.ParticipationService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** realtime에 줄 면접 정보 (docs/design/core-grpc.md) */
data class InterviewInfo(
    val roomId: Long,
    val scheduleType: ScheduleType,
    val waitingRoomOpensAt: Instant,
    /** 면접을 시작하는 시각. 시작 전 자유방은 null이다 */
    val startsAt: Instant?,
    val duration: Duration,
    val participants: List<InterviewParticipant>,
)

data class InterviewParticipant(
    val memberId: Long,
    val nickname: String,
    val avatarId: Int,
    val role: ReservationRole,
    val careerLevel: CareerLevel?,
    val intervieweeCount: Int,
    val interviewerCount: Int,
)

sealed interface InterviewLookup {
    data class Found(
        val info: InterviewInfo,
    ) : InterviewLookup

    /** 없는 방이거나 아직 공개 전인 방 */
    data object NotFound : InterviewLookup

    /** 취소된 방이거나 realtime이 종료를 보고한 방 */
    data object Closed : InterviewLookup
}

@Service
class InterviewQueryService(
    private val roomRepository: InterviewRoomRepository,
    private val reservationRepository: ReservationRepository,
    private val participationService: ParticipationService,
    private val clock: Clock,
) {
    /** 방과 참가자를 한 읽기 트랜잭션에서 읽는다. 시각 검사는 하지 않는다. 대기실 오픈 전과 종료 시각 뒤는 realtime이 판단한다 */
    @Transactional(readOnly = true)
    fun find(roomId: Long): InterviewLookup {
        val room = roomRepository.findById(roomId).orElse(null)
        if (room == null || !room.isOpenedAt(clock.instant())) return InterviewLookup.NotFound
        if (room.canceledAt != null || room.finishedAt != null) return InterviewLookup.Closed

        val rows =
            reservationRepository.findParticipants(roomId).filter { p ->
                val ok = p.nickname != null && p.avatarId != null
                if (!ok) {
                    // 예약은 온보딩이 끝나야 하므로 있어서는 안 되는 행이다. 한 명 때문에 방 전체가 막히지 않게 뺀다
                    log.error("프로필이 없는 회원의 예약이 있다: roomId={}, memberId={}", roomId, p.memberId)
                }
                ok
            }
        val countsByMember = participationService.ofAll(rows.map { it.memberId })
        val participants =
            rows.map { p ->
                val avatarId =
                    when (p.role) {
                        ReservationRole.INTERVIEWER -> Avatar.forInterviewer(p.reservationId)
                        ReservationRole.INTERVIEWEE -> p.avatarId!!.toInt()
                    }
                val counts = countsByMember.getValue(p.memberId)
                InterviewParticipant(
                    memberId = p.memberId,
                    nickname = p.nickname!!,
                    avatarId = avatarId,
                    role = p.role,
                    careerLevel = p.careerLevel,
                    intervieweeCount = counts.interviewee,
                    interviewerCount = counts.interviewer,
                )
            }
        return InterviewLookup.Found(
            InterviewInfo(roomId, room.scheduleType, room.waitingRoomOpensAt, room.interviewStartsAt, INTERVIEW_LENGTH, participants),
        )
    }

    private companion object {
        val INTERVIEW_LENGTH: Duration = com.depromeet.core.reservation.domain.RoomStatus.INTERVIEW_LENGTH
        val log = LoggerFactory.getLogger(InterviewQueryService::class.java)
    }
}
