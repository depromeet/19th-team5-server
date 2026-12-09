package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.InterviewQuestion
import com.depromeet.core.reservation.service.InterviewQuestionInput
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull

/** 글자 수 규칙은 서비스에서 검사한다 */
data class QuestionItemRequest(
    @field:NotNull
    @field:Schema(description = "질문. 1~200글자", example = "예약 완료율을 어떤 지표로 확인했나요?")
    val question: String?,
    @field:NotNull
    @field:Schema(description = "질문 의도. 1~200글자", example = "성과를 판단한 근거를 확인한다")
    val intent: String?,
    @field:Schema(description = "모범 답변 방향. 선택. 비우거나 null이면 없는 것으로 본다. 500글자까지, 줄바꿈 허용", example = "지표 정의, 측정 방법, 결과를 설명한다")
    val answerGuide: String?,
)

@Schema(description = "질문 목록 전체. 빈 배열을 보내면 목록이 비워진다")
data class SaveQuestionsRequest(
    @field:NotNull
    @field:Schema(description = "화면 순서대로. 개수 제한은 없다")
    val items: List<QuestionItemRequest?>?,
) {
    /** 목록 안의 null 원소, 빠진 필드는 400이라 호출하는 쪽이 null을 받으면 400으로 바꾼다 */
    fun toInputs(): List<InterviewQuestionInput>? =
        items?.map { item ->
            val question = item?.question ?: return null
            val intent = item.intent ?: return null
            InterviewQuestionInput(question, intent, item.answerGuide)
        }
}

data class QuestionItemResponse(
    val question: String,
    val intent: String,
    val answerGuide: String?,
) {
    companion object {
        fun from(question: InterviewQuestion): QuestionItemResponse =
            QuestionItemResponse(question.question, question.intent, question.answerGuide)
    }
}

data class QuestionListResponse(
    val items: List<QuestionItemResponse>,
) {
    companion object {
        fun from(questions: List<InterviewQuestion>): QuestionListResponse = QuestionListResponse(questions.map(QuestionItemResponse::from))
    }
}
