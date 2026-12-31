package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * 회원이 낸 서비스 평가 (docs/design/service-review.md 「데이터」).
 * INSERT만 하고 바꾸지 않는다.
 */
@Entity
@Table(name = "service_review")
class ServiceReview(
    memberId: Long,
    milestone: Int,
    rating: Int,
    comment: String?,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Column(nullable = false, updatable = false)
    var milestone: Int = milestone
        protected set

    @Column(nullable = false, updatable = false, columnDefinition = "smallint")
    var rating: Short = rating.toShort()
        protected set

    @Column(updatable = false, length = 1000)
    var comment: String? = comment
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}
