package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.reservation.domain.InterviewQuestion
import com.depromeet.core.reservation.domain.InterviewQuestionPolicy
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewQuestionRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 준비 질문 한 개의 입력. 값 규칙은 [InterviewQuestionService.replace]가 검사한다 */
data class InterviewQuestionInput(
    val question: String,
    val intent: String,
    val answerGuide: String?,
)

/**
 * 면접관의 면접자별 준비 질문 조회·저장 (docs/design/question.md).
 *
 * - 질문은 (내 면접관 예약, 면접자 예약) 쌍에 건다. 면접관마다 같은 면접자에게 각자 목록을 가진다
 * - 저장은 목록 전체를 바꾼다. 내 면접관 예약 행을 먼저 잠가, 같은 면접관의 저장이 서로의 지우기·넣기를 섞지 않게 한다 (ADR-0040과 같은 방식)
 * - 두 탭이 같은 목록을 고치면 나중에 도착한 저장이 이긴다. 버전 비교는 하지 않는다 (#84)
 * - 저장은 대기실이 열린 때부터 면접을 시작하기 전까지 받는다. 조회는 막지 않는다 (QST-01). 자유방은 만들자마자 대기실이 열린다
 *
 * 검증 순서: 400 → 없는 방·취소된 방 404 → 이 방 면접관이 아님 403 → 맡은 면접자가 아님 404 → (저장) 대기실이 열리기 전이거나 면접이 시작됨 409.
 */
@Service
class InterviewQuestionService(
    private val questionRepository: InterviewQuestionRepository,
    private val evaluationRepository: EvaluationRepository,
    private val reservationRepository: ReservationRepository,
    private val roomRepository: InterviewRoomRepository,
    private val memberService: MemberService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun list(
        memberId: Long,
        roles: Set<MemberRole>,
        roomId: Long,
        intervieweeId: Long,
    ): List<InterviewQuestion> {
        memberService.getActive(memberId)
        return checkNotNull(
            transaction.execute {
                val room = findOpenRoom(roomId)
                authorizationService.check(Permission.QUESTION_READ, context(memberId, roles, room))
                val mine =
                    reservationRepository.findActiveReservation(roomId, memberId)?.takeIf { it.role == ReservationRole.INTERVIEWER }
                        ?: throw BusinessException(ErrorCode.FORBIDDEN)
                val mineId = checkNotNull(mine.id)
                requireTarget(roomId, mineId, intervieweeId)
                questionRepository.findAllByInterviewerReservationIdAndIntervieweeReservationIdOrderByPosition(mineId, intervieweeId)
            },
        )
    }

    fun replace(
        memberId: Long,
        roles: Set<MemberRole>,
        roomId: Long,
        intervieweeId: Long,
        items: List<InterviewQuestionInput>,
    ): List<InterviewQuestion> {
        if (items.size > InterviewQuestionPolicy.COUNT_MAX) throw BusinessException(ErrorCode.INVALID_REQUEST)
        val normalized = items.map(::validated)
        memberService.getActive(memberId)
        return checkNotNull(
            transaction.execute {
                val room = findOpenRoom(roomId)
                authorizationService.check(Permission.QUESTION_WRITE, context(memberId, roles, room))
                // 권한 검사 뒤 잠금 사이에 면접자로 다시 예약했을 수 있으니 잠근 예약의 역할을 다시 본다
                val mine =
                    reservationRepository.findActiveForUpdate(roomId, memberId)?.takeIf { it.role == ReservationRole.INTERVIEWER }
                        ?: throw BusinessException(ErrorCode.FORBIDDEN)
                val mineId = checkNotNull(mine.id)
                requireTarget(roomId, mineId, intervieweeId)

                val now = clock.instant()
                if (now < room.waitingRoomOpensAt) throw BusinessException(ErrorCode.QUESTION_NOT_OPEN)
                if (room.interviewStartsAt?.let { now >= it } == true) throw BusinessException(ErrorCode.QUESTION_CLOSED)
                questionRepository.deleteSheet(mineId, intervieweeId)
                questionRepository.saveAll(
                    normalized.mapIndexed { index, item ->
                        InterviewQuestion(mineId, intervieweeId, index, item.question, item.intent, item.answerGuide, now)
                    },
                )
            },
        )
    }

    /** 규칙에 맞으면 저장할 값(모범 답변 방향이 비어 있으면 null)을 돌려주고, 아니면 400 */
    private fun validated(input: InterviewQuestionInput): InterviewQuestionInput {
        val answerGuide = input.answerGuide?.takeIf { it.isNotBlank() }
        val valid =
            InterviewQuestionPolicy.isValidQuestion(input.question) &&
                InterviewQuestionPolicy.isValidIntent(input.intent) &&
                (answerGuide == null || InterviewQuestionPolicy.isValidAnswerGuide(answerGuide))
        if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return InterviewQuestionInput(input.question, input.intent, answerGuide)
    }

    /** 취소된 방은 없는 방과 같은 404다. 취소하면 예약이 모두 취소되어 질문을 쓸 사람이 없다 */
    private fun findOpenRoom(roomId: Long): InterviewRoom {
        val room = roomRepository.findById(roomId).orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }
        if (room.canceledAt != null) throw BusinessException(ErrorCode.NOT_FOUND)
        return room
    }

    /** 이 방에서 내가 맡은 면접자(취소·탈퇴하지 않은 면접자 예약)가 아니면 404 */
    private fun requireTarget(
        roomId: Long,
        mineId: Long,
        intervieweeId: Long,
    ) {
        if (evaluationRepository.findTargets(roomId, mineId).none { it.id == intervieweeId }) throw BusinessException(ErrorCode.NOT_FOUND)
    }

    private fun context(
        memberId: Long,
        roles: Set<MemberRole>,
        room: InterviewRoom,
    ): AuthorizationContext {
        val facts = RoomAuthorizationFacts.of(room, reservationRepository.findRoomFacts(checkNotNull(room.id)))
        return AuthorizationContext(memberId, roles, AuthorizationResource.Room(facts))
    }
}
