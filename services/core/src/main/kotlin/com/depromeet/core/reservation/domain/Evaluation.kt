package com.depromeet.core.reservation.domain

import jakarta.persistence.CollectionTable
import jakarta.persistence.Column
import jakarta.persistence.ElementCollection
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.JoinColumn
import jakarta.persistence.Table
import java.time.Instant

/**
 * 면접관이 면접자 한 명에게 낸 평가표 (docs/design/evaluation.md 「데이터」).
 * 회원이 아니라 예약 쌍에 건다. 낸 뒤에는 고치지 않으므로 바꾸는 메서드가 없다.
 * 입력 규칙은 [EvaluationPolicy]가 확인한 뒤에 만든다.
 */
@Entity
@Table(name = "evaluation")
class Evaluation(
    interviewerReservationId: Long,
    intervieweeReservationId: Long,
    keywords: Set<EvaluationKeyword>,
    comment: String?,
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

    /** 좋았던 점과 개선점을 함께 담는다. 그룹은 키워드 코드가 정한다 */
    @ElementCollection
    @CollectionTable(name = "evaluation_keyword", joinColumns = [JoinColumn(name = "evaluation_id")])
    @Enumerated(EnumType.STRING)
    @Column(name = "code", nullable = false, length = 40)
    var keywords: MutableSet<EvaluationKeyword> = keywords.toMutableSet()
        protected set

    @Column(updatable = false)
    var comment: String? = comment
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}
