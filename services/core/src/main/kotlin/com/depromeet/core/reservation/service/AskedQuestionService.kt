package com.depromeet.core.reservation.service

import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.repository.AskedQuestionRecord
import com.depromeet.core.reservation.repository.AskedQuestionRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 저장된 실시간 질문. gRPC 응답 조립에 쓴다 */
data class SavedAskedQuestion(
    val id: Long,
    val roomId: Long,
    val interviewerMemberId: Long,
    val targetMemberId: Long,
    val text: String,
    val askedAt: Instant,
)

/** 실시간 질문 저장 결과 */
sealed interface CreateQuestionResult {
    data class Saved(
        val question: SavedAskedQuestion,
    ) : CreateQuestionResult

    /** 없는 방, 공개 전 방, 그 방에 해당 역할의 예약이 없는 회원(탈퇴 포함) */
    data object NotFound : CreateQuestionResult

    /** 취소·종료된 방, 노쇼 참가자, 다른 방의 request_id 재사용 */
    data object Closed : CreateQuestionResult
}

/**
 * 실시간으로 출제한 질문을 저장한다 (docs/design/core-grpc.md, RFC-0002, ADR-0054).
 *
 * - `request_id` 기반 멱등성(AIP-155)을 먼저 확인해, 방이 종료된 뒤의 재시도에도 최초 응답을 돌려준다
 * - `asked_question`은 append-only이고 `request_id` 유니크 제약이 동시 중복을 막으므로 방 행을 잠그지 않는다
 */
@Service
class AskedQuestionService(
    private val roomRepository: InterviewRoomRepository,
    private val reservationRepository: ReservationRepository,
    private val memberRepository: MemberRepository,
    private val askedQuestionRepository: AskedQuestionRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun create(
        roomId: Long,
        interviewerMemberId: Long,
        targetMemberId: Long,
        text: String,
        askTime: Instant,
        requestId: UUID,
    ): CreateQuestionResult =
        checkNotNull(
            transaction.execute {
                val existing = askedQuestionRepository.findByRequestIdWithMembers(requestId)
                if (existing != null) {
                    return@execute existingResult(roomId, existing)
                }

                val room = roomRepository.findById(roomId).orElse(null)
                val now = clock.instant()
                if (room == null || !room.isOpenedAt(now)) return@execute CreateQuestionResult.NotFound
                if (room.canceledAt != null || room.finishedAt != null) return@execute CreateQuestionResult.Closed

                val interviewer = findParticipant(roomId, interviewerMemberId, ReservationRole.INTERVIEWER)
                if (interviewer is ParticipantLookup.Error) return@execute interviewer.result
                val interviewee = findParticipant(roomId, targetMemberId, ReservationRole.INTERVIEWEE)
                if (interviewee is ParticipantLookup.Error) return@execute interviewee.result

                val insertedId =
                    askedQuestionRepository.insertIfAbsent(
                        interviewerReservationId = (interviewer as ParticipantLookup.Found).reservationId,
                        intervieweeReservationId = (interviewee as ParticipantLookup.Found).reservationId,
                        text = text,
                        askedAt = askTime,
                        requestId = requestId,
                        now = now,
                    )
                if (insertedId != null) {
                    CreateQuestionResult.Saved(
                        SavedAskedQuestion(
                            id = insertedId,
                            roomId = roomId,
                            interviewerMemberId = interviewerMemberId,
                            targetMemberId = targetMemberId,
                            text = text,
                            askedAt = askTime,
                        ),
                    )
                } else {
                    val concurrent =
                        checkNotNull(askedQuestionRepository.findByRequestIdWithMembers(requestId)) {
                            "request_id 충돌 뒤 기존 질문을 찾지 못했다: $requestId"
                        }
                    existingResult(roomId, concurrent)
                }
            },
        )

    private fun existingResult(
        roomId: Long,
        record: AskedQuestionRecord,
    ): CreateQuestionResult {
        if (record.roomId != roomId) return CreateQuestionResult.Closed
        return CreateQuestionResult.Saved(
            SavedAskedQuestion(
                id = record.id,
                roomId = record.roomId,
                interviewerMemberId = record.interviewerMemberId,
                targetMemberId = record.targetMemberId,
                text = record.text,
                askedAt = record.askedAt,
            ),
        )
    }

    private fun findParticipant(
        roomId: Long,
        memberId: Long,
        expectedRole: ReservationRole,
    ): ParticipantLookup {
        val reservation =
            reservationRepository
                .findActiveReservation(roomId, memberId)
                ?.takeIf { it.role == expectedRole }
                ?.takeIf { memberRepository.findById(memberId).get().status != MemberStatus.WITHDRAWN }
                ?: return ParticipantLookup.Error(CreateQuestionResult.NotFound)
        if (reservation.status == ReservationStatus.NO_SHOW) {
            return ParticipantLookup.Error(CreateQuestionResult.Closed)
        }
        return ParticipantLookup.Found(checkNotNull(reservation.id))
    }

    private sealed interface ParticipantLookup {
        data class Found(
            val reservationId: Long,
        ) : ParticipantLookup

        data class Error(
            val result: CreateQuestionResult,
        ) : ParticipantLookup
    }
}
