package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * 면접관이 면접자 한 명을 위해 준비한 질문 한 개 (docs/design/question.md).
 * 회원이 아니라 예약 쌍에 건다. 저장은 목록 전체를 바꾸는 방식이라 행을 고치지 않는다.
 * 입력 규칙은 [InterviewQuestionPolicy]가 확인한 뒤에 만든다.
 */
@Entity
@Table(name = "interview_question")
class InterviewQuestion(
    interviewerReservationId: Long,
    intervieweeReservationId: Long,
    position: Int,
    question: String,
    intent: String,
    answerGuide: String?,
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
    var position: Int = position
        protected set

    @Column(nullable = false, updatable = false)
    var question: String = question
        protected set

    @Column(nullable = false, updatable = false)
    var intent: String = intent
        protected set

    @Column(updatable = false)
    var answerGuide: String? = answerGuide
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}
