package com.depromeet.core.reservation.domain

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.MemberStatus
import java.time.Instant

/** 예약에 기록되는 방 역할. */
enum class ReservationRole {
    INTERVIEWER,
    INTERVIEWEE,
}

enum class ReservationStatus {
    RESERVED,
    ATTENDED,
    CANCELED,
    NO_SHOW,
}

/** 한 방의 예약 참가 관계와 권한 판단에 필요한 시간 정보. */
data class RoomAuthorizationFacts(
    val roomId: Long,
    val reservations: List<RoomReservationFact>,
    val waitingRoomOpensAt: Instant,
    /** 조기 종료를 반영한 종료 시각. 시작 전 자유방은 null이다 */
    val interviewEndsAt: Instant?,
    /** 시작 전 자유방은 null이다 */
    val evaluationDeadline: Instant?,
) {
    companion object {
        fun of(
            room: InterviewRoom,
            reservations: List<RoomReservationFact>,
        ) = RoomAuthorizationFacts(
            roomId = checkNotNull(room.id),
            reservations = reservations,
            waitingRoomOpensAt = room.waitingRoomOpensAt,
            interviewEndsAt = room.scheduledEndsAt?.let { EvaluationPolicy.finishedAt(it, room.finishedAt) },
            evaluationDeadline = room.scheduledEndsAt?.let(EvaluationPolicy::deadline),
        )
    }
}

/** 서류를 볼 면접자 한 명: 면접자 예약 ID와 그 회원의 공개 정보 */
data class IntervieweeProfile(
    val reservationId: Long,
    val memberId: Long,
    val nickname: String?,
    val avatarId: Short?,
    val careerLevel: CareerLevel?,
)

/** 예약 저장소가 반환하는 방 참가 사실. 참가 중 예약 정의를 이 모델 한곳에 둔다. */
data class RoomReservationFact(
    val roomId: Long,
    val memberId: Long,
    val role: ReservationRole,
    val reservationStatus: ReservationStatus,
    val memberStatus: MemberStatus,
    val droppedOutAt: Instant? = null,
)
