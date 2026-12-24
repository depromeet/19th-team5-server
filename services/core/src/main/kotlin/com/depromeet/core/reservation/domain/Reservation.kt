package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** 예약이 취소된 이유. 취소되지 않은 예약은 사유가 없다 */
enum class ReservationCancelReason {
    /** 본인 취소 */
    MEMBER,

    /** 운영자 또는 인원 미달로 방이 취소됨 */
    ROOM_CANCELED,
}

/**
 * 회원 한 명이 방 하나에 한 역할로 잡은 자리 (docs/design/reservation.md 「예약과 면접권」).
 * 같은 방을 취소하고 다시 예약하면 새 행이 생긴다. 면접권 증감은 `ticket_transaction`에 따로 남긴다 (ADR-0063).
 * 취소와 방 취소는 조건부 UPDATE로 바꾼다 ([com.depromeet.core.reservation.repository.ReservationRepository]).
 */
@Entity
@Table(name = "reservation")
class Reservation(
    roomId: Long,
    memberId: Long,
    role: ReservationRole,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var roomId: Long = roomId
        protected set

    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    var role: ReservationRole = role
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: ReservationStatus = ReservationStatus.RESERVED
        protected set

    @Enumerated(EnumType.STRING)
    @Column
    var cancelReason: ReservationCancelReason? = null
        protected set

    /** 면접관이 평가표 제출 조건을 마쳐 면접권을 받은 시각. 지급 코드는 평가표 PR에서 만든다 */
    @Column
    var rewardedAt: Instant? = null
        protected set

    /** 대기실에 처음 들어온 시각. realtime이 알린다 (INT-01) */
    @Column
    var attendedAt: Instant? = null
        protected set

    /** 면접 중 5분 유예가 끝나 이탈로 확정된 시각 (INT-11). 상태는 `NO_SHOW`다 */
    @Column
    var droppedOutAt: Instant? = null
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set
}
