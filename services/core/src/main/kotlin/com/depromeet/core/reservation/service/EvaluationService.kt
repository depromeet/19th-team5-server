package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.Evaluation
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.domain.EvaluationKeywordGroup
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/** 면접관이 평가해야 하는 면접자 한 명. [id]는 면접자 예약 ID라서 다른 회원의 회원 ID가 나가지 않는다 */
data class EvaluationInterviewee(
    val id: Long,
    val nickname: String,
    val submitted: Boolean,
)

data class EvaluationStatus(
    val deadline: Instant,
    val interviewees: List<EvaluationInterviewee>,
)

/** 낸 수와 맡은 수, 이 제출로 면접권을 받았으면 1 */
data class EvaluationSubmitResult(
    val submittedCount: Int,
    val totalCount: Int,
    val ticketGranted: Int,
)

/**
 * 평가표 제출과 제출 현황 (docs/design/evaluation.md).
 *
 * - 제출은 내 면접관 예약 행을 먼저 잠그고 확인한다. 같은 면접관의 제출이 서로의 INSERT를 놓치지 않게 하려는 것이다 (ADR-0040)
 * - `now`는 잠금을 잡은 뒤에 읽는다. 기다리다 깨어난 요청이 잠금 전 시각으로 마감을 통과하면 안 된다
 * - 판단은 [AuthorizationService] 한곳에서 한다. 이 서비스는 DB에서 방 참가 사실을 읽어 넘기고, 시간 구간 밖은 명세대로
 *   403이 아니라 409 `EVALUATION_CLOSED`로 바꾸려고 구간을 먼저 본다
 */
@Service
class EvaluationService(
    private val evaluationRepository: EvaluationRepository,
    private val reservationRepository: ReservationRepository,
    private val roomRepository: InterviewRoomRepository,
    private val memberService: MemberService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** 내가 맡은 면접자와 마감. 시간 제한은 없다. 이 방의 면접관 예약자만 볼 수 있다 */
    fun status(
        memberId: Long,
        roles: Set<MemberRole>,
        roomId: Long,
    ): EvaluationStatus {
        memberService.getActive(memberId)
        val room = findRoom(roomId)
        authorizationService.check(Permission.EVALUATION_READ, context(memberId, roles, AuthorizationResource.Room(factsOf(room))))
        val mine = checkNotNull(reservationRepository.findActiveReservation(roomId, memberId)) { "면접관 예약이 없다" }
        return EvaluationStatus(
            deadline = EvaluationPolicy.deadline(room.startsAt),
            interviewees =
                evaluationRepository.findTargets(roomId, checkNotNull(mine.id)).map {
                    EvaluationInterviewee(it.id, checkNotNull(it.nickname), it.submitted)
                },
        )
    }

    /**
     * 검증 순서(명세): 400 → 없는 방 404 → 이 방 면접관이 아님 403 → 대상이 아님 404 → 시간 밖 409 `EVALUATION_CLOSED`
     * → 이미 냄 409 `ALREADY_EVALUATED`. 여러 조건이 겹쳐도 먼저 나온 하나만 준다.
     */
    fun submit(
        memberId: Long,
        roles: Set<MemberRole>,
        roomId: Long,
        input: EvaluationInput,
    ): EvaluationSubmitResult {
        val comment = input.validated()
        memberService.getActive(memberId)
        return checkNotNull(
            transaction.execute {
                val room = findRoom(roomId)
                val facts = factsOf(room)
                authorizationService.check(Permission.EVALUATION_READ, context(memberId, roles, AuthorizationResource.Room(facts)))

                val mine =
                    reservationRepository.findActiveForUpdate(roomId, memberId)
                        ?: throw BusinessException(ErrorCode.FORBIDDEN)
                val mineId = checkNotNull(mine.id)
                val targets = evaluationRepository.findTargets(roomId, mineId)
                val target = targets.firstOrNull { it.id == input.intervieweeId } ?: throw BusinessException(ErrorCode.NOT_FOUND)

                val now = clock.instant()
                if (!EvaluationPolicy.isOpenAt(room.startsAt, now, room.finishedAt)) throw BusinessException(ErrorCode.EVALUATION_CLOSED)
                authorizationService.check(
                    Permission.EVALUATION_SUBMIT,
                    context(memberId, roles, AuthorizationResource.RoomAction(facts, target.memberId)),
                    now,
                )
                if (target.submitted) throw BusinessException(ErrorCode.ALREADY_EVALUATED)

                evaluationRepository.save(Evaluation(mineId, target.id, input.keywords(), comment, now))

                val submitted = targets.count { it.submitted } + 1
                val granted = submitted == targets.size && reservationRepository.grantReward(mineId, now) == 1
                EvaluationSubmitResult(submitted, targets.size, if (granted) 1 else 0)
            },
        )
    }

    private fun findRoom(roomId: Long): InterviewRoom =
        roomRepository.findById(roomId).orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }

    /** 권한 판단에 넘기는 방 참가 사실. 시각은 방 시작 시각에서 구한다 */
    private fun factsOf(room: InterviewRoom): RoomAuthorizationFacts {
        val id = checkNotNull(room.id)
        return RoomAuthorizationFacts(
            roomId = id,
            reservations = reservationRepository.findRoomFacts(id),
            startsAt = room.startsAt,
            interviewEndsAt = EvaluationPolicy.finishedAt(room.startsAt, room.finishedAt),
            evaluationDeadline = EvaluationPolicy.deadline(room.startsAt),
        )
    }

    private fun context(
        memberId: Long,
        roles: Set<MemberRole>,
        resource: AuthorizationResource,
    ) = AuthorizationContext(memberId, roles, resource)
}

/** 평가표 입력. 값 규칙은 [validated]가 검사한다 */
data class EvaluationInput(
    val intervieweeId: Long,
    val goodKeywords: List<EvaluationKeyword>,
    val improvementKeywords: List<EvaluationKeyword>,
    val comment: String?,
) {
    fun keywords(): Set<EvaluationKeyword> = (goodKeywords + improvementKeywords).toSet()

    /** 규칙에 맞으면 저장할 한 줄 평(비어 있으면 null)을 돌려주고, 아니면 400 */
    fun validated(): String? {
        if (!EvaluationPolicy.isValidKeywords(goodKeywords, EvaluationKeywordGroup.GOOD) ||
            !EvaluationPolicy.isValidKeywords(improvementKeywords, EvaluationKeywordGroup.IMPROVEMENT)
        ) {
            throw BusinessException(ErrorCode.INVALID_REQUEST)
        }
        val normalized = comment?.takeIf { it.isNotBlank() }
        if (normalized != null && !EvaluationPolicy.isValidComment(normalized)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return normalized
    }
}
