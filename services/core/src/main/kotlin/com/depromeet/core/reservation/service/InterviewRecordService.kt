package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.repository.AskedQuestionRepository
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.repository.ReservationWithRoom
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** 면접 기록 한 줄. [keywords]는 면접자 기록이면 내가 받은 것, 면접관 기록이면 내가 낸 것이다 */
data class InterviewRecord(
    val reservationId: Long,
    val role: ReservationRole,
    val roomTitle: String,
    val startsAt: Instant?,
    val scheduleType: ScheduleType,
    val startedAt: Instant?,
    val questionCount: Int,
    /** 결과가 열렸는가. 면접관 기록은 내가 쓴 평가라 항상 true다 */
    val resultOpen: Boolean,
    val keywords: List<EvaluationKeyword>,
)

/**
 * 마이페이지 면접 기록 목록 (docs/design/interview-record.md).
 * 출석한 예약을 최신순으로 주고, 질문 수·키워드·결과 공개 여부는 예약 묶음으로 한 번씩 읽는다(N+1 없음).
 */
@Service
class InterviewRecordService(
    private val reservationRepository: ReservationRepository,
    private val evaluationRepository: EvaluationRepository,
    private val askedQuestionRepository: AskedQuestionRepository,
    private val resultService: ResultService,
    private val memberService: MemberService,
    private val clock: Clock,
) {
    fun list(
        memberId: Long,
        months: Int,
    ): List<InterviewRecord> {
        if (months !in MONTHS_RANGE) throw BusinessException(ErrorCode.INVALID_REQUEST)
        memberService.getActive(memberId)
        val now = clock.instant()
        val since = now.atZone(ZoneOffset.UTC).minusMonths(months.toLong()).toInstant()
        val attended =
            reservationRepository
                .findAllWithRoom(memberId, listOf(ReservationStatus.ATTENDED))
                .filter { it.room.waitingRoomOpensAt >= since }
                .sortedWith(compareByDescending<ReservationWithRoom> { it.room.waitingRoomOpensAt }.thenByDescending { it.reservation.id })
        if (attended.isEmpty()) return emptyList()

        val ids = attended.map { checkNotNull(it.reservation.id) }
        val keywordRows = evaluationRepository.findKeywordRowsByReservations(ids)
        val receivedBy = keywordRows.groupBy { it.intervieweeReservationId }
        val givenBy = keywordRows.groupBy { it.interviewerReservationId }
        val questionCounts = askedQuestionRepository.countByReservations(ids).associate { it.reservationId to it.count.toInt() }
        val intervieweeRoomIds =
            attended.filter { it.reservation.role == ReservationRole.INTERVIEWEE }.map { it.reservation.roomId }.distinct()
        val interviewersByRoom =
            if (intervieweeRoomIds.isEmpty()) {
                emptyMap()
            } else {
                evaluationRepository.findRoomInterviewersByRooms(intervieweeRoomIds).groupBy { it.roomId }
            }

        return attended.map { found ->
            val reservation = found.reservation
            val id = checkNotNull(reservation.id)
            val isInterviewee = reservation.role == ReservationRole.INTERVIEWEE
            val rows = (if (isInterviewee) receivedBy else givenBy)[id].orEmpty()
            val open =
                !isInterviewee ||
                    resultService.isOpen(
                        found.room.scheduledEndsAt,
                        now,
                        interviewersByRoom[reservation.roomId].orEmpty(),
                        rows.map { it.interviewerReservationId }.toSet(),
                    )
            InterviewRecord(
                reservationId = id,
                role = reservation.role,
                roomTitle = found.room.title,
                startsAt = found.room.startsAt,
                scheduleType = found.room.scheduleType,
                startedAt = found.room.startedAt,
                questionCount = questionCounts[id] ?: 0,
                resultOpen = open,
                keywords = if (open) topKeywords(rows.map { EvaluationKeyword.valueOf(it.code) }) else emptyList(),
            )
        }
    }

    /** `NONE`은 빼고, 많이 나온 순서로 [KEYWORD_LIMIT]개. 같으면 좋았던 점 먼저, 키워드 목록 순서 */
    private fun topKeywords(all: List<EvaluationKeyword>): List<EvaluationKeyword> =
        all
            .filter { it != EvaluationKeyword.NONE }
            .groupingBy { it }
            .eachCount()
            .entries
            .sortedWith(compareByDescending<Map.Entry<EvaluationKeyword, Int>> { it.value }.thenBy { it.key.group }.thenBy { it.key })
            .take(KEYWORD_LIMIT)
            .map { it.key }

    companion object {
        const val DEFAULT_MONTHS = 3
        val MONTHS_RANGE = 1..12
        const val KEYWORD_LIMIT = 3
    }
}
