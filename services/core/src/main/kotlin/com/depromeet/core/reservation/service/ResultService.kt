package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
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

/** 면접관 한 명이 낸 평가. 면접관은 「면접관 1」처럼 번호와 닉네임·아바타로 보인다. 키워드는 합산하지 않고 면접관별로 둔다 */
data class ResultInterviewer(
    val label: String,
    val nickname: String?,
    val avatarId: Int?,
    val keywords: List<EvaluationKeyword>,
    val comment: String?,
)

/** 면접자가 받는 결과 봉투. 질문 기록은 정책이 정해지지 않아 아직 담지 않는다 */
data class FeedbackResult(
    val room: InterviewRoom,
    val interviewers: List<ResultInterviewer>,
    val participation: ParticipationCounts,
    val ticketBalance: Int,
)

/**
 * 결과 봉투 (docs/design/evaluation.md 「결과 봉투」).
 *
 * - 예약한 면접자 본인만 본다. 남의 예약, 없는 예약, 면접관 예약, 취소된 예약은 구분하지 않고 404다
 * - 그 방의 유효한 면접관(취소·노쇼·탈퇴 제외) 전원이 평가표를 내면 즉시, 아니면 면접 당일 24시에 열린다 (정책 EVL-03).
 *   닫혀 있으면 409 `RESULT_NOT_READY`. 면접관 번호는 방의 면접관 예약 ID 순으로 고정한다
 * - 예약과 방은 한 쿼리로 읽는다. 따로 읽으면 그 사이 방 취소가 끼어들 수 있다
 */
@Service
class ResultService(
    private val reservationRepository: ReservationRepository,
    private val evaluationRepository: EvaluationRepository,
    private val memberService: MemberService,
    private val participationService: ParticipationService,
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
                val byInterviewer = evaluations.associateBy { it.interviewerReservationId }
                val interviewers = evaluationRepository.findRoomInterviewers(reservation.roomId)
                val required =
                    interviewers.filter {
                        it.status != ReservationStatus.CANCELED.name && it.status != ReservationStatus.NO_SHOW.name && !it.withdrawn
                    }
                val allSubmitted = required.isNotEmpty() && required.all { it.reservationId in byInterviewer }
                if (!EvaluationPolicy.isResultOpenAt(found.room.startsAt, now, allSubmitted)) {
                    throw BusinessException(ErrorCode.RESULT_NOT_READY)
                }
                FeedbackResult(
                    room = found.room,
                    interviewers =
                        interviewers
                            .filter { it.status != ReservationStatus.CANCELED.name || it.reservationId in byInterviewer }
                            .withIndex()
                            .mapNotNull { (index, interviewer) ->
                                byInterviewer[interviewer.reservationId]?.let { evaluation ->
                                    ResultInterviewer(
                                        label = "면접관 ${index + 1}",
                                        nickname = interviewer.nickname,
                                        avatarId = interviewer.avatarId,
                                        keywords = evaluation.keywords.sortedWith(compareBy<EvaluationKeyword> { it.group }.thenBy { it }),
                                        comment = evaluation.comment,
                                    )
                                }
                            },
                    participation = participationService.of(memberId),
                    ticketBalance = reservationRepository.ticketBalance(memberId).toInt(),
                )
            },
        )
    }
}
