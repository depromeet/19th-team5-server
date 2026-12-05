package com.depromeet.core.reservation.domain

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

/** 예약 생성 권한을 판단할 때 예약 도메인이 조회해 전달하는 사실. */
data class ReservationCreationFacts(
    val memberId: Long,
    val memberStatus: MemberStatus,
    val onboardingCompleted: Boolean,
    val startsAt: Instant,
    val role: ReservationRole,
    val hasInterviewProfile: Boolean,
)

/** 한 방의 예약 참가 관계와 권한 판단에 필요한 시간 정보. */
data class RoomAuthorizationFacts(
    val roomId: Long,
    val reservations: List<RoomReservationFact>,
    val startsAt: Instant,
    val interviewEndsAt: Instant,
    val evaluationDeadline: Instant,
)

/** 예약 저장소가 반환하는 방 참가 사실. 참가 중 예약 정의를 이 모델 한곳에 둔다. */
data class RoomReservationFact(
    val roomId: Long,
    val memberId: Long,
    val role: ReservationRole,
    val reservationStatus: ReservationStatus,
    val memberStatus: MemberStatus,
)
