package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ActivityLevel
import io.swagger.v3.oas.annotations.media.Schema

@Schema(description = "활동 레벨. 면접 횟수로 계산한다. 최고 레벨이면 next와 interviewsToNext는 null이다")
data class ActivityLevelResponse(
    @field:Schema(description = "현재 레벨 단계", example = "2")
    val current: Int,
    @field:Schema(description = "현재 레벨 이름(개발 임시값)", example = "활동 레벨 2")
    val name: String,
    @field:Schema(description = "다음 레벨 단계", example = "3", nullable = true)
    val next: Int?,
    @field:Schema(description = "다음 레벨까지 필요한 면접 횟수", example = "5", nullable = true)
    val interviewsToNext: Int?,
) {
    companion object {
        fun from(level: ActivityLevel): ActivityLevelResponse =
            ActivityLevelResponse(level.current, level.name, level.next, level.interviewsToNext)
    }
}
