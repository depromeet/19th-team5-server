package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.service.FeedbackResult
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "결과를 받은 면접방")
data class ResultRoomResponse(
    @field:Schema(example = "인성면접 A룸")
    val title: String,
    val startsAt: Instant,
)

@Schema(description = "받은 키워드와 횟수. 한 번이라도 받은 키워드만 담는다")
data class ResultKeywordResponse(
    @field:Schema(example = "SPECIFIC_EXAMPLE")
    val code: String,
    @field:Schema(description = "화면에 보여 줄 이름(개발 임시값)", example = "구체적인 사례")
    val label: String,
    @field:Schema(description = "GOOD(좋았던 점) 또는 IMPROVEMENT(개선점)", example = "GOOD")
    val type: String,
    @field:Schema(description = "이 키워드를 고른 면접관 수", example = "2")
    val count: Int,
)

@Schema(description = "면접관이 남긴 한 줄 평. 면접관은 번호로만 구분한다")
data class ResultCommentResponse(
    @field:Schema(example = "면접관 1")
    val interviewerLabel: String,
    @field:Schema(example = "사례를 구체적으로 설명했어요.")
    val text: String,
)

@Schema(description = "면접에서 다룬 질문 기록")
data class ResultQuestionResponse(
    val question: String,
    val intent: String,
    val answerGuide: String?,
)

@Schema(description = "결과 봉투. 평가가 하나도 없으면 keywords와 comments가 빈 배열이다")
data class ResultResponse(
    val room: ResultRoomResponse,
    val keywords: List<ResultKeywordResponse>,
    val comments: List<ResultCommentResponse>,
    @field:Schema(description = "질문 기록. 준비 질문 API가 생기기 전까지 항상 빈 배열이다(개발 임시값)")
    val questions: List<ResultQuestionResponse>,
    @field:Schema(description = "내가 면접자로 참여한 횟수", example = "3")
    val intervieweeCount: Int,
    @field:Schema(description = "내가 면접관으로 참여한 횟수", example = "1")
    val interviewerCount: Int,
    @field:Schema(description = "조회 시점의 면접권 잔액", example = "2")
    val ticketBalance: Int,
) {
    companion object {
        fun from(result: FeedbackResult): ResultResponse =
            ResultResponse(
                room = ResultRoomResponse(result.room.title, result.room.startsAt),
                keywords =
                    result.keywords.map {
                        ResultKeywordResponse(it.keyword.name, it.keyword.label, it.keyword.group.name, it.count)
                    },
                comments = result.comments.map { ResultCommentResponse(it.interviewerLabel, it.text) },
                questions = emptyList(),
                intervieweeCount = result.participation.interviewee,
                interviewerCount = result.participation.interviewer,
                ticketBalance = result.ticketBalance,
            )
    }
}
