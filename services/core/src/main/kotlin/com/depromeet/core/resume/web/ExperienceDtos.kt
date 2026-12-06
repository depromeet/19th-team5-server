package com.depromeet.core.resume.web

import com.depromeet.core.resume.domain.Experience
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 글자 수·기간 규칙은 서비스에서 검사한다. 월은 `YYYY-MM` 문자열로 받아 컨트롤러에서 바꾼다 */
data class CreateExperienceRequest(
    @field:NotNull
    @field:Schema(description = "제목. 1~50글자", example = "서비스 개선 프로젝트")
    val title: String?,
    @field:NotNull
    @field:Schema(description = "역할. 1~30글자", example = "기획·개발")
    val role: String?,
    @field:NotNull
    @field:Schema(description = "내용. 1~700글자, 줄바꿈 허용", example = "사용자 피드백을 분석해 온보딩을 개선했다")
    val description: String?,
    @field:NotNull
    @field:Schema(description = "시작 월 `YYYY-MM`. 이번 달 이하", example = "2024-03")
    val startMonth: String?,
    @field:Schema(description = "종료 월 `YYYY-MM`. null이면 재직 중", example = "2024-12", nullable = true)
    val endMonth: String?,
)

/** 문서 전용. 컨트롤러는 「안 보냄」과 「null」을 구분하려고 본문을 Map으로 받는다 */
@Schema(description = "바꿀 필드만 보낸다. endMonth만 null을 보낼 수 있다(재직 중으로 바꿈)")
internal data class ChangeExperienceRequest(
    val title: String?,
    val role: String?,
    val description: String?,
    @field:Schema(example = "2024-03")
    val startMonth: String?,
    @field:Schema(example = "2024-12", nullable = true)
    val endMonth: String?,
)

data class ExperienceResponse(
    val id: Long,
    val title: String,
    @field:Schema(example = "2024-03")
    val startMonth: String,
    @field:Schema(example = "2024-12", nullable = true)
    val endMonth: String?,
    val role: String,
    val description: String,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        fun from(experience: Experience): ExperienceResponse =
            ExperienceResponse(
                id = experience.id!!,
                title = experience.title,
                startMonth = experience.startMonth.toString(),
                endMonth = experience.endMonth?.toString(),
                role = experience.role,
                description = experience.description,
                createdAt = experience.createdAt,
                updatedAt = experience.updatedAt,
            )
    }
}

data class ExperienceListResponse(
    val items: List<ExperienceResponse>,
)
