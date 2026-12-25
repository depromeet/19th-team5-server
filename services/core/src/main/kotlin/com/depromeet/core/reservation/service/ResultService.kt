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
import com.depromeet.core.reservation.repository.AskedQuestionRepository
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.InterviewerLikeRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.repository.RoomInterviewer
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/** 면접관 한 명이 낸 평가. 면접관은 닉네임·아바타로 보이고, [interviewerId]는 좋아요를 보낼 때 가리키는 면접관 예약 ID다. 키워드는 합산하지 않고 면접관별로 둔다 */
data class ResultInterviewer(
    val interviewerId: Long,
    val liked: Boolean,
    val nickname: String?,
    val avatarId: Int?,
    val keywords: List<EvaluationKeyword>,
    val comment: String?,
)

/** 면접자가 면접 중 실시간으로 받은 질문 하나 (EVL-03, INT-14) */
data class ResultQuestion(
    val questionId: Long,
    val text: String,
    val askedAt: Instant,
)

/** 면접자가 받는 결과 봉투 */
data class FeedbackResult(
    val room: InterviewRoom,
    /** 실제 면접 종료 시각. 조기 종료를 반영하고, 종료 통지가 없으면 시작 50분 뒤다 */
    val endedAt: Instant,
    /** 실제 면접 길이(분) */
    val durationMinutes: Int,
    /** 결과가 열린 시각(피드백 도착) */
    val resultOpenedAt: Instant,
    val interviewers: List<ResultInterviewer>,
    val questions: List<ResultQuestion>,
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
 * - 종료 시각은 평가표를 읽은 뒤 다시 읽는다. 평가는 종료가 저장된 뒤에도 들어오므로, 처음 읽은 값을 쓰면 새 평가와 옛 종료 시각이 섞인다
 */
@Service
class ResultService(
    private val reservationRepository: ReservationRepository,
    private val roomRepository: InterviewRoomRepository,
    private val evaluationRepository: EvaluationRepository,
    private val askedQuestionRepository: AskedQuestionRepository,
    private val likeRepository: InterviewerLikeRepository,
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
                if (!isOpen(found.room.scheduledEndsAt, now, interviewers, byInterviewer.keys)) {
                    throw BusinessException(ErrorCode.RESULT_NOT_READY)
                }
                val liked = likeRepository.findGivenInterviewerIds(reservationId).toSet()
                val questions =
                    askedQuestionRepository
                        .findAllByIntervieweeReservationIdOrderByAskedAtAscIdAsc(reservationId)
                        .map { ResultQuestion(checkNotNull(it.id), it.text, it.askedAt) }
                val finishedAt = roomRepository.findFinishedAt(reservation.roomId)
                val endsAt = checkNotNull(found.room.scheduledEndsAt)
                FeedbackResult(
                    room = found.room,
                    endedAt = EvaluationPolicy.finishedAt(endsAt, finishedAt),
                    durationMinutes =
                        EvaluationPolicy
                            .interviewMinutes(
                                checkNotNull(found.room.interviewStartsAt),
                                endsAt,
                                finishedAt,
                            ).toInt(),
                    resultOpenedAt = openedAt(endsAt, interviewers, byInterviewer.mapValues { it.value.createdAt }),
                    interviewers =
                        interviewers
                            .filter { it.status != ReservationStatus.CANCELED.name || it.reservationId in byInterviewer }
                            .mapNotNull { interviewer ->
                                byInterviewer[interviewer.reservationId]?.let { evaluation ->
                                    ResultInterviewer(
                                        interviewerId = interviewer.reservationId,
                                        liked = interviewer.reservationId in liked,
                                        nickname = interviewer.nickname,
                                        avatarId = interviewer.avatarId,
                                        keywords = evaluation.keywords.sortedWith(compareBy<EvaluationKeyword> { it.group }.thenBy { it }),
                                        comment = evaluation.comment,
                                    )
                                }
                            },
                    questions = questions,
                    participation = participationService.of(memberId),
                    ticketBalance = reservationRepository.ticketBalance(memberId).toInt(),
                )
            },
        )
    }

    /**
     * 이 면접자 예약의 결과가 열렸는지. 좋아요는 결과 봉투와 같은 판정으로 연다 (docs/design/like.md).
     * 판정은 [result]와 같은 [isOpen]을 쓴다.
     */
    fun isResultOpen(
        intervieweeReservationId: Long,
        roomId: Long,
        endsAt: Instant?,
        now: Instant,
    ): Boolean =
        checkNotNull(
            transaction.execute {
                val evaluatedBy =
                    evaluationRepository
                        .findAllByIntervieweeReservationIdOrderByInterviewerReservationId(intervieweeReservationId)
                        .map { it.interviewerReservationId }
                        .toSet()
                isOpen(endsAt, now, evaluationRepository.findRoomInterviewers(roomId), evaluatedBy)
            },
        )

    /** 결과 봉투와 면접 기록이 같은 공개 판정을 쓴다. [endsAt]은 예정 종료 시각이고, 시작 전 자유방은 null이라 닫혀 있다 */
    fun isOpen(
        endsAt: Instant?,
        now: Instant,
        interviewers: List<RoomInterviewer>,
        evaluatedBy: Set<Long>,
    ): Boolean = endsAt != null && EvaluationPolicy.isResultOpenAt(endsAt, now, allSubmitted(interviewers, evaluatedBy))

    /** 결과가 열린 시각. [isOpen]이 참일 때만 부른다. [submittedAt]은 면접관 예약 ID별 평가표 제출 시각이다 */
    private fun openedAt(
        endsAt: Instant,
        interviewers: List<RoomInterviewer>,
        submittedAt: Map<Long, Instant>,
    ): Instant =
        EvaluationPolicy.resultOpenedAt(
            endsAt,
            required(interviewers).mapNotNull { submittedAt[it.reservationId] },
            allSubmitted(interviewers, submittedAt.keys),
        )

    /** 평가표를 기다리는 면접관: 취소·노쇼·탈퇴가 아닌 면접관 예약 */
    private fun required(interviewers: List<RoomInterviewer>): List<RoomInterviewer> =
        interviewers.filter {
            it.status != ReservationStatus.CANCELED.name && it.status != ReservationStatus.NO_SHOW.name && !it.withdrawn
        }

    private fun allSubmitted(
        interviewers: List<RoomInterviewer>,
        evaluatedBy: Set<Long>,
    ): Boolean = required(interviewers).let { required -> required.isNotEmpty() && required.all { it.reservationId in evaluatedBy } }
}
