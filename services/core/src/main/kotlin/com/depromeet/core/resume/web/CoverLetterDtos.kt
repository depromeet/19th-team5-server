package com.depromeet.core.resume.web

import com.depromeet.core.resume.domain.CoverLetter
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 글자 수·이모지 규칙은 서비스에서 검사한다 */
data class CreateCoverLetterRequest(
    @field:NotNull
    @field:Schema(description = "제목. 1~50글자", example = "지원 동기 중심 자소서")
    val title: String?,
    @field:NotNull
    @field:Schema(description = "본문. 1~1,500글자, 줄바꿈 허용", example = "자유롭게 작성한 자기소개서 내용")
    val content: String?,
)

/** 문서 전용. 컨트롤러는 모르는 키를 거절하려고 본문을 Map으로 받는다 */
@Schema(description = "바꿀 필드만 보낸다. 둘 중 하나 이상. null은 보낼 수 없다")
internal data class ChangeCoverLetterRequest(
    val title: String?,
    val content: String?,
)

data class CoverLetterResponse(
    val id: Long,
    val title: String,
    val content: String,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    companion object {
        fun from(coverLetter: CoverLetter): CoverLetterResponse =
            CoverLetterResponse(
                id = coverLetter.id!!,
                title = coverLetter.title,
                content = coverLetter.content,
                createdAt = coverLetter.createdAt,
                updatedAt = coverLetter.updatedAt,
            )
    }
}

data class CoverLetterListResponse(
    val items: List<CoverLetterResponse>,
)
