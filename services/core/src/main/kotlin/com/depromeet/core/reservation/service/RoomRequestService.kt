package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.RoomRequest
import com.depromeet.core.reservation.domain.RoomRequestPolicy
import com.depromeet.core.reservation.domain.RoomRequestStatus
import com.depromeet.core.reservation.repository.RoomRequestRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/** 개설 요청 입력. 값은 아직 검사하지 않았다 */
data class NewRoomRequest(
    val title: String,
    val startsAt: Instant,
    val reason: String,
)

/** 이번 주 개설 요청 한도 */
data class RoomRequestQuota(
    val used: Int,
    val limit: Int,
    val resetsAt: Instant,
) {
    val remaining: Int get() = maxOf(limit - used, 0)
}

data class SubmittedRoomRequest(
    val request: RoomRequest,
    val quota: RoomRequestQuota,
)

/**
 * 면접방 개설 요청 (docs/design/reservation.md 「개설 요청」).
 *
 * - 접수는 회원 행을 잠그고 이번 주 접수 수를 센 뒤 넣는다. 같은 회원이 동시에 보내도 한도를 넘지 않는다
 * - 검사 순서: 400 입력 → 409 온보딩 전 → 403 이용 제한 → 409 한도
 * - 액세스 토큰은 탈퇴 뒤에도 만료까지 유효하므로(ADR-0005) 부르는 회원이 탈퇴했는지 먼저 본다 (401)
 * - 역할(ADMIN) 확인은 라우트 권한이 한다. 여기서는 하지 않는다
 */
@Service
class RoomRequestService(
    private val repository: RoomRequestRepository,
    private val memberService: MemberService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun submit(
        memberId: Long,
        input: NewRoomRequest,
    ): SubmittedRoomRequest =
        checkNotNull(
            transaction.execute {
                val member = memberService.lockForWithdrawal(memberId)
                val now = clock.instant()
                val valid =
                    RoomRequestPolicy.isValidTitle(input.title) &&
                        RoomRequestPolicy.isValidReason(input.reason) &&
                        RoomRequestPolicy.isValidStart(input.startsAt, now)
                if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)
                if (member.nickname == null) throw BusinessException(ErrorCode.NOT_ONBOARDED)
                if (member.statusAt(now) == MemberStatus.RESTRICTED) throw BusinessException(ErrorCode.MEMBER_RESTRICTED)

                val used = countThisWeek(memberId, now)
                if (used >= RoomRequestPolicy.WEEKLY_LIMIT) throw BusinessException(ErrorCode.ROOM_REQUEST_LIMIT_EXCEEDED)

                val saved = repository.save(RoomRequest(memberId, input.title, input.startsAt, input.reason, now))
                SubmittedRoomRequest(saved, quotaOf(used + 1, now))
            },
        )

    /** 이번 주 남은 횟수. 온보딩 전·이용 제한 회원도 볼 수 있다 */
    fun quota(memberId: Long): RoomRequestQuota {
        memberService.getActive(memberId)
        val now = clock.instant()
        return quotaOf(countThisWeek(memberId, now), now)
    }

    /** 운영자 목록. 오래된 요청부터 */
    fun list(adminId: Long): List<RoomRequest> {
        memberService.getActive(adminId)
        return repository.findAllByOrderByCreatedAtAscIdAsc()
    }

    /**
     * 검토를 시작한다. 요청 행을 잠그고 바꾸며, 이미 검토 중이거나 개설된 요청은 현재 상태를 그대로 돌려준다.
     * [status]는 `IN_REVIEW`만 받는다. 개설 완료는 방을 등록할 때 정해진다
     */
    fun startReview(
        adminId: Long,
        requestId: Long,
        status: RoomRequestStatus,
    ): RoomRequest {
        memberService.getActive(adminId)
        if (status != RoomRequestStatus.IN_REVIEW) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return checkNotNull(
            transaction.execute {
                val request = repository.findByIdForUpdate(requestId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
                request.startReview(clock.instant())
                request
            },
        )
    }

    /** 탈퇴 트랜잭션 안에서, 회원 행을 FOR UPDATE로 잠근 뒤에 부른다 (ADR-0024) */
    fun deleteAllOf(memberId: Long) {
        repository.deleteAllByMemberId(memberId)
    }

    /** `now`가 속한 주 `[월요일 0시, 다음 월요일 0시)`만 센다. 조회 중에 다음 주 요청이 들어와도 섞이지 않는다 */
    private fun countThisWeek(
        memberId: Long,
        now: Instant,
    ): Int =
        repository
            .countByMemberIdAndCreatedAtGreaterThanEqualAndCreatedAtLessThan(
                memberId,
                RoomRequestPolicy.weekStart(now),
                RoomRequestPolicy.resetsAt(now),
            ).toInt()

    private fun quotaOf(
        used: Int,
        now: Instant,
    ) = RoomRequestQuota(used, RoomRequestPolicy.WEEKLY_LIMIT, RoomRequestPolicy.resetsAt(now))
}
