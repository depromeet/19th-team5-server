package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.service.IntervieweeDocuments
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "자기소개서. 면접관에게는 내용만 보인다")
data class DocumentCoverLetterResponse(
    val content: String,
)

@Schema(description = "경험")
data class DocumentExperienceResponse(
    val title: String,
    @field:Schema(example = "2025-03")
    val startMonth: String,
    @field:Schema(description = "null이면 재직 중", example = "2025-08", nullable = true)
    val endMonth: String?,
    val role: String,
    val description: String,
)

@Schema(description = "포트폴리오. 완료된 것만 나온다. 면접관에게는 파일 이름·크기·읽기 링크만 보인다")
data class DocumentPortfolioResponse(
    @field:Schema(example = "내 포트폴리오.pdf")
    val fileName: String,
    @field:Schema(description = "파일 크기(바이트)", example = "1048576")
    val sizeBytes: Long,
    @field:Schema(description = "파일을 열 수 있는 URL. 로그에 남기지 않는다")
    val url: String,
    @field:Schema(description = "이 시각 뒤에는 URL이 거절된다. 평가 마감까지 최대 5분")
    val expiresAt: Instant,
)

@Schema(description = "면접자 한 명의 서류. 회원 ID와 이메일은 내려주지 않는다")
data class IntervieweeDocumentResponse(
    @field:Schema(description = "면접자 예약 ID. 평가표 제출의 `intervieweeId`와 같다", example = "501")
    val intervieweeId: Long,
    @field:Schema(example = "차분한 수달")
    val nickname: String,
    @field:Schema(description = "아바타 번호", example = "1")
    val avatarId: Int,
    @field:Schema(example = "UNDER_1Y", nullable = true)
    val careerLevel: String?,
    @field:Schema(description = "면접자로 참여한 횟수", example = "3")
    val intervieweeCount: Int,
    @field:Schema(description = "면접관으로 참여한 횟수", example = "1")
    val interviewerCount: Int,
    val coverLetters: List<DocumentCoverLetterResponse>,
    val experiences: List<DocumentExperienceResponse>,
    @field:Schema(description = "완료된 포트폴리오. 나중에 올린 것 먼저, 없으면 빈 배열이다. 업로드 중인 것은 나오지 않는다")
    val portfolios: List<DocumentPortfolioResponse>,
) {
    companion object {
        fun from(documents: IntervieweeDocuments): IntervieweeDocumentResponse =
            IntervieweeDocumentResponse(
                intervieweeId = documents.reservationId,
                nickname = documents.nickname,
                avatarId = documents.avatarId,
                careerLevel = documents.careerLevel?.name,
                intervieweeCount = documents.participation.interviewee,
                interviewerCount = documents.participation.interviewer,
                coverLetters = documents.coverLetters.map { DocumentCoverLetterResponse(it.content) },
                experiences =
                    documents.experiences.map {
                        DocumentExperienceResponse(it.title, it.startMonth.toString(), it.endMonth?.toString(), it.role, it.description)
                    },
                portfolios =
                    documents.portfolios.map { DocumentPortfolioResponse(it.fileName, it.sizeBytes, it.url, it.expiresAt) },
            )
    }
}

data class IntervieweeDocumentListResponse(
    val items: List<IntervieweeDocumentResponse>,
)
