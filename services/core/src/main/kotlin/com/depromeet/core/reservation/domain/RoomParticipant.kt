package com.depromeet.core.reservation.domain

import com.depromeet.core.member.domain.CareerLevel

/** 방에 예약한 참가자 한 명. 취소하지 않았고 탈퇴하지 않은 회원만 이 모양으로 나온다 */
data class RoomParticipant(
    val reservationId: Long,
    val memberId: Long,
    val nickname: String?,
    val avatarId: Short?,
    val careerLevel: CareerLevel?,
    val role: ReservationRole,
)
