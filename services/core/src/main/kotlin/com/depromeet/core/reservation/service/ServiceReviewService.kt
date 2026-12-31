package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.ServiceReviewPolicy
import com.depromeet.core.reservation.repository.ServiceReviewRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 서비스 평가 제출 (정책 EVL-04, docs/design/service-review.md) */
@Service
class ServiceReviewService(
    private val repository: ServiceReviewRepository,
    private val participationService: ParticipationService,
    private val memberService: MemberService,
    private val authorizationService: AuthorizationService,
    private val transaction: TransactionTemplate,
    private val clock: Clock,
) {
    fun submit(
        memberId: Long,
        roles: Set<MemberRole>,
        rating: Int,
        comment: String?,
    ) {
        authorizationService.check(
            Permission.SERVICE_REVIEW_WRITE,
            AuthorizationContext(memberId, roles, AuthorizationResource.None),
        )
        val validComment = comment?.takeIf { it.isNotBlank() }
        if (validComment != null && !ServiceReviewPolicy.isValidComment(validComment)) {
            throw BusinessException(ErrorCode.INVALID_REQUEST)
        }
        memberService.getActive(memberId)
        transaction.executeWithoutResult {
            val counts = participationService.of(memberId)
            val milestone = (counts.interviewee + counts.interviewer) / INTERVIEWS_PER_REVIEW
            val inserted =
                if (milestone < 1 || repository.existsByMemberIdAndMilestoneGreaterThanEqual(memberId, milestone)) {
                    0
                } else {
                    repository.insertIfAbsent(memberId, milestone, rating, validComment, clock.instant())
                }
            if (inserted == 0) throw BusinessException(ErrorCode.SERVICE_REVIEW_NOT_DUE)
        }
    }

    private companion object {
        const val INTERVIEWS_PER_REVIEW = 3
    }
}
