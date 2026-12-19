package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * 면접자가 면접관에게 보낸 좋아요 (docs/design/like.md 「데이터」).
 * 회원이 아니라 예약 쌍에 건다. 보내고 거두는 것은 INSERT·DELETE뿐이라 바꾸는 메서드가 없다.
 */
@Entity
@Table(name = "interviewer_like")
class InterviewerLike(
    intervieweeReservationId: Long,
    interviewerReservationId: Long,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var intervieweeReservationId: Long = intervieweeReservationId
        protected set

    @Column(nullable = false, updatable = false)
    var interviewerReservationId: Long = interviewerReservationId
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}
