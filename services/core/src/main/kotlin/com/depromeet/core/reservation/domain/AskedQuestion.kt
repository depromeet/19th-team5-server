package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.util.UUID

/**
 * 면접 중 실시간으로 출제한 질문 한 개 (docs/design/core-grpc.md, docs/design/evaluation.md, 정책 INT-09·EVL-03).
 * 준비 질문([InterviewQuestion])과 분리하며, 평가표·준비 질문·좋아요와 같게 회원이 아니라 예약 쌍에 건다.
 * 본문 규칙은 [InterviewQuestionPolicy.isValidQuestion]과 같다 (QST-01, COM-02).
 */
@Entity
@Table(name = "asked_question")
class AskedQuestion(
    interviewerReservationId: Long,
    intervieweeReservationId: Long,
    text: String,
    askedAt: Instant,
    requestId: UUID,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var interviewerReservationId: Long = interviewerReservationId
        protected set

    @Column(nullable = false, updatable = false)
    var intervieweeReservationId: Long = intervieweeReservationId
        protected set

    @Column(nullable = false, updatable = false)
    var text: String = text
        protected set

    @Column(nullable = false, updatable = false)
    var askedAt: Instant = askedAt
        protected set

    @Column(nullable = false, updatable = false, unique = true)
    var requestId: UUID = requestId
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}
