package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.repository.InterviewQuestionRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.ZoneId

/** 보관함의 질문 한 개 */
data class ArchivedQuestionItem(
    val question: String,
    val intent: String,
    val answerGuide: String?,
)

/** 보관함의 한 묶음: 한 방에서 내가 쓴 질문들. 면접자는 구분하지 않는다 */
data class QuestionArchiveGroup(
    val roomId: Long,
    val startsAt: Instant?,
    val scheduleType: ScheduleType,
    val questions: List<ArchivedQuestionItem>,
)

/**
 * 내 질문 보관함 (docs/design/question.md 「내 질문 보관함」).
 * 내가 면접관으로 쓴 질문을 방별로 묶어 최근 방부터 준다. 직군과 개수 제한은 다루지 않는다.
 */
@Service
class QuestionArchiveService(
    private val questionRepository: InterviewQuestionRepository,
    private val memberService: MemberService,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun archive(
        memberId: Long,
        months: Int,
    ): List<QuestionArchiveGroup> {
        if (months !in MONTHS_RANGE) throw BusinessException(ErrorCode.INVALID_REQUEST)
        memberService.getActive(memberId)
        val since =
            clock
                .instant()
                .atZone(SEOUL)
                .minusMonths(months.toLong())
                .toInstant()
        return questionRepository
            .findArchive(memberId, since)
            .groupBy { it.roomId }
            .map { (_, rows) ->
                val first = rows.first()
                QuestionArchiveGroup(
                    roomId = first.roomId,
                    startsAt = first.startsAt,
                    scheduleType = first.scheduleType,
                    questions = rows.map { ArchivedQuestionItem(it.question, it.intent, it.answerGuide) },
                )
            }
    }

    companion object {
        const val DEFAULT_MONTHS = 3
        val MONTHS_RANGE = 1..12
        private val SEOUL: ZoneId = ZoneId.of("Asia/Seoul")
    }
}
