package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.QuestionArchiveGroup
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

data class QuestionArchiveGroupResponse(
    val roomId: Long,
    @field:Schema(description = "자유방은 null", nullable = true)
    val startsAt: Instant?,
    val scheduleType: ScheduleType,
    @field:Schema(description = "화면 순서대로. 1개 이상")
    val questions: List<QuestionItemResponse>,
)

@Schema(description = "최근 방부터. 질문을 쓴 면접자가 없으면 빈 배열")
data class QuestionArchiveResponse(
    val groups: List<QuestionArchiveGroupResponse>,
) {
    companion object {
        fun from(groups: List<QuestionArchiveGroup>): QuestionArchiveResponse =
            QuestionArchiveResponse(
                groups.map { group ->
                    QuestionArchiveGroupResponse(
                        group.roomId,
                        group.startsAt,
                        group.scheduleType,
                        group.questions.map { QuestionItemResponse(it.question, it.intent, it.answerGuide) },
                    )
                },
            )
    }
}
