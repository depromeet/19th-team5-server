package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.ActivityLevel
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 받은 키워드와 그 횟수. 평가표 여러 장에서 같은 키워드가 나오면 합친다 */
data class ResultKeyword(
    val keyword: EvaluationKeyword,
    val count: Int,
)

/** 한 줄 평. 면접관은 닉네임이 아니라 「면접관 1」처럼 번호로만 보인다 */
data class ResultComment(
    val interviewerLabel: String,
    val text: String,
)

/** 면접자가 받는 결과 봉투. 질문 기록은 정책이 정해지지 않아 아직 담지 않는다 */
data class FeedbackResult(
    val room: InterviewRoom,
    val keywords: List<ResultKeyword>,
    val comments: List<ResultComment>,
    val activityLevel: ActivityLevel,
    val ticketBalance: Int,
)

/**
 * 결과 봉투 (docs/design/evaluation.md 「결과 봉투」).
 *
 * - 예약한 면접자 본인만 본다. 남의 예약, 없는 예약, 면접관 예약, 취소된 예약은 구분하지 않고 404다
 * - 면접관이 낸 평가표부터 즉시 보인다 (정책 EVL-03). 평가표가 하나도 없고 평가 마감 전이면 409 `RESULT_NOT_READY`
 * - 예약과 방은 한 쿼리로 읽는다. 따로 읽으면 그 사이 방 취소가 끼어들 수 있다
 */
@Service
class ResultService(
    private val reservationRepository: ReservationRepository,
    private val evaluationRepository: EvaluationRepository,
    private val memberService: MemberService,
    private val activityService: ActivityService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager).apply { isReadOnly = true }

    fun result(
        memberId: Long,
        roles: Set<MemberRole>,
        reservationId: Long,
    ): FeedbackResult {
        memberService.getActive(memberId)
        val found = reservationRepository.findWithRoom(reservationId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val reservation = found.reservation
        if (reservation.role != ReservationRole.INTERVIEWEE || reservation.status == ReservationStatus.CANCELED) {
            throw BusinessException(ErrorCode.NOT_FOUND)
        }
        val now = clock.instant()
        authorizationService.check(
            Permission.FEEDBACK_READ,
            AuthorizationContext(memberId, roles, AuthorizationResource.Owned(reservation.memberId)),
        )
        return checkNotNull(
            transaction.execute {
                val evaluations = evaluationRepository.findAllByIntervieweeReservationIdOrderByInterviewerReservationId(reservationId)
                if (!EvaluationPolicy.isResultOpenAt(found.room.startsAt, now, evaluations.isNotEmpty())) {
                    throw BusinessException(ErrorCode.RESULT_NOT_READY)
                }
                FeedbackResult(
                    room = found.room,
                    keywords =
                        evaluations
                            .flatMap { it.keywords }
                            .groupingBy { it }
                            .eachCount()
                            .map { ResultKeyword(it.key, it.value) }
                            .sortedWith(compareBy<ResultKeyword> { it.keyword.group }.thenByDescending { it.count }.thenBy { it.keyword }),
                    comments =
                        evaluations.withIndex().mapNotNull { (index, evaluation) ->
                            evaluation.comment?.let { ResultComment("면접관 ${index + 1}", it) }
                        },
                    activityLevel = activityService.of(memberId).level,
                    ticketBalance = reservationRepository.ticketBalance(memberId).toInt(),
                )
            },
        )
    }
}
