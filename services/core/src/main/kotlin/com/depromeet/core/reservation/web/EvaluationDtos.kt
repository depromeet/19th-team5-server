package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.service.EvaluationInput
import com.depromeet.core.reservation.service.EvaluationStatus
import com.depromeet.core.reservation.service.EvaluationSubmitResult
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/**
 * 값 규칙(키워드 그룹·개수·중복, 한 줄 평 길이)은 서비스에서 검사한다. 여기서는 빠진 칸만 거른다.
 * 모르는 키워드 코드는 JSON 변환에서 400이 된다.
 */
data class SubmitEvaluationRequest(
    @field:NotNull
    @field:Schema(description = "평가할 면접자의 예약 ID. 이 방의 면접자 예약이어야 한다", example = "501")
    val intervieweeId: Long?,
    @field:NotNull
    @field:Schema(
        description = "좋았던 점 키워드 1개 이상(개수 제한 없음), 중복 불가",
        example = "[\"CONFIDENT_ATTITUDE\", \"SPECIFIC_EXAMPLE\"]",
    )
    val goodKeywords: List<EvaluationKeyword>?,
    @field:NotNull
    @field:Schema(description = "아쉬운 점 키워드 1개 이상(개수 제한 없음), 중복 불가. `NONE`(없어요)은 다른 키워드와 함께 보낼 수 없다", example = "[\"LACKS_EVIDENCE\"]")
    val improvementKeywords: List<EvaluationKeyword>?,
    @field:Schema(description = "한 줄 평(선택). 100글자 이내, 줄바꿈 불가. 비어 있으면 없는 것으로 본다", example = "사례를 구체적으로 설명했어요.", nullable = true)
    val comment: String? = null,
) {
    fun toInput() = EvaluationInput(intervieweeId!!, goodKeywords!!, improvementKeywords!!, comment)
}

@Schema(description = "이 면접관이 평가해야 하는 면접자 한 명")
data class EvaluationIntervieweeResponse(
    @field:Schema(description = "면접자 예약 ID. 회원 ID는 내려주지 않는다", example = "501")
    val intervieweeId: Long,
    @field:Schema(example = "차분한 수달")
    val nickname: String,
    @field:Schema(description = "아바타 번호", example = "1")
    val avatarId: Int,
    @field:Schema(description = "이 면접관이 평가표를 이미 냈는지")
    val submitted: Boolean,
)

@Schema(description = "내 평가 제출 현황과 마감")
data class EvaluationStatusResponse(
    @field:Schema(description = "평가표 마감 시각. 면접이 끝난 날 23:59:59(KST). 이 시각 정각까지 낼 수 있다", example = "2026-12-04T14:59:59Z")
    val deadline: Instant?,
    val interviewees: List<EvaluationIntervieweeResponse>,
) {
    companion object {
        fun from(status: EvaluationStatus) =
            EvaluationStatusResponse(
                deadline = status.deadline,
                interviewees = status.interviewees.map { EvaluationIntervieweeResponse(it.id, it.nickname, it.avatarId, it.submitted) },
            )
    }
}

@Schema(description = "제출 결과")
data class SubmitEvaluationResponse(
    @field:Schema(description = "이 면접관이 지금까지 낸 평가표 수", example = "1")
    val submittedCount: Int,
    @field:Schema(description = "이 면접관이 맡은 평가표 수. 취소된 예약과 탈퇴한 면접자는 세지 않는다", example = "2")
    val totalCount: Int,
    @field:Schema(description = "이 제출로 맡은 평가표를 모두 마쳐 면접권을 받았으면 1, 아니면 0", example = "0")
    val ticketGranted: Int,
) {
    companion object {
        fun from(result: EvaluationSubmitResult) = SubmitEvaluationResponse(result.submittedCount, result.totalCount, result.ticketGranted)
    }
}
