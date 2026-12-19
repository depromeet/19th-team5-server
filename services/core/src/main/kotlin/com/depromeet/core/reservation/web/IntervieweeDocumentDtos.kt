package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.service.IntervieweeDocuments
import io.swagger.v3.oas.annotations.media.Schema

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

@Schema(description = "면접자 한 명의 서류. 회원 ID와 이메일은 내려주지 않는다")
data class IntervieweeDocumentResponse(
    @field:Schema(description = "면접자 예약 ID. 평가표 제출의 `intervieweeId`와 같다", example = "501")
    val intervieweeId: Long,
    @field:Schema(example = "차분한 수달")
    val nickname: String,
    @field:Schema(example = "UNDER_1Y", nullable = true)
    val careerLevel: String?,
    @field:Schema(description = "면접자로 참여한 횟수", example = "3")
    val intervieweeCount: Int,
    @field:Schema(description = "면접관으로 참여한 횟수", example = "1")
    val interviewerCount: Int,
    val coverLetters: List<DocumentCoverLetterResponse>,
    val experiences: List<DocumentExperienceResponse>,
    @field:Schema(description = "포트폴리오 API가 생기기 전까지 항상 빈 배열이다(개발 임시값)")
    val portfolios: List<String>,
) {
    companion object {
        fun from(documents: IntervieweeDocuments): IntervieweeDocumentResponse =
            IntervieweeDocumentResponse(
                intervieweeId = documents.reservationId,
                nickname = documents.nickname,
                careerLevel = documents.careerLevel?.name,
                intervieweeCount = documents.participation.interviewee,
                interviewerCount = documents.participation.interviewer,
                coverLetters = documents.coverLetters.map { DocumentCoverLetterResponse(it.content) },
                experiences =
                    documents.experiences.map {
                        DocumentExperienceResponse(it.title, it.startMonth.toString(), it.endMonth?.toString(), it.role, it.description)
                    },
                portfolios = emptyList(),
            )
    }
}

data class IntervieweeDocumentListResponse(
    val items: List<IntervieweeDocumentResponse>,
)
