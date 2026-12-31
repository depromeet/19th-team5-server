package com.depromeet.core.reservation.repository

import com.depromeet.core.reservation.domain.ServiceReview
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface ServiceReviewRepository : JpaRepository<ServiceReview, Long> {
    fun existsByMemberIdAndMilestoneGreaterThanEqual(
        memberId: Long,
        milestone: Int,
    ): Boolean

    /**
     * 평가를 저장하고 넣은 행 수를 돌려준다. 같은 구간의 요청이 겹치면 유니크 제약이 한 행만 남기고
     * 진 쪽은 0을 받는다. 그래서 잠그지 않는다 (docs/design/service-review.md 「API」).
     */
    @Modifying
    @Query(
        value =
            """
            INSERT INTO service_review (member_id, milestone, rating, comment, created_at)
            VALUES (:memberId, :milestone, :rating, :comment, :now)
            ON CONFLICT (member_id, milestone) DO NOTHING
            """,
        nativeQuery = true,
    )
    fun insertIfAbsent(
        memberId: Long,
        milestone: Int,
        rating: Int,
        comment: String?,
        now: Instant,
    ): Int
}
