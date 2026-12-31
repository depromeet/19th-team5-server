package com.depromeet.core.reservation.web

import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.Digits
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotNull
import java.math.BigDecimal

data class SubmitServiceReviewRequest(
    @field:NotNull
    // 정수 타입으로 받으면 4.5가 4로 잘려 저장되므로 BigDecimal로 받아 거른다
    @field:Digits(integer = 1, fraction = 0)
    @field:Min(1)
    @field:Max(5)
    @field:Schema(description = "별점. 1~5 정수", example = "4", type = "integer")
    val rating: BigDecimal?,
    @field:Schema(description = "한 줄 평(선택). 100글자 이내, 줄바꿈 불가. 비어 있으면 없는 것으로 본다", example = "매칭이 편했어요", nullable = true)
    val comment: String? = null,
)
