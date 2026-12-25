package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.FeedbackResult
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "결과를 받은 면접방")
data class ResultRoomResponse(
    @field:Schema(example = "인성면접 A룸")
    val title: String,
    @field:Schema(description = "자유방은 null", nullable = true)
    val startsAt: Instant?,
    val scheduleType: ScheduleType,
    @field:Schema(description = "운영자가 자유방의 면접을 시작한 시각. 정규방은 null", nullable = true)
    val startedAt: Instant?,
    @field:Schema(description = "실제 면접 종료 시각. 면접관 조기 종료를 반영하고, 종료 통지를 받지 못한 방은 시작 50분 뒤로 본다")
    val endedAt: Instant,
    @field:Schema(description = "실제 면접 진행 길이(분, 내림). 대기실 준비가 끝난 시각부터 종료까지이고 0 이상이다", example = "30")
    val durationMinutes: Int,
)

@Schema(description = "면접관이 고른 키워드 하나")
data class ResultKeywordResponse(
    @field:Schema(example = "SPECIFIC_EXAMPLE")
    val code: String,
    @field:Schema(description = "화면에 보여 줄 이름(개발 임시값)", example = "구체적인 사례")
    val label: String,
    @field:Schema(description = "GOOD(좋았던 점) 또는 IMPROVEMENT(개선점)", example = "GOOD")
    val type: String,
)

@Schema(description = "면접관 한 명이 낸 평가. 면접관은 닉네임·아바타로 보이고 회원 ID와 예약 ID는 없다")
data class ResultInterviewerResponse(
    @field:Schema(description = "면접관 예약 ID. 좋아요를 보낼 때 가리키는 값이고 회원 ID가 아니다", example = "701")
    val interviewerId: Long,
    @field:Schema(description = "내가 이 면접관에게 좋아요를 보냈는가", example = "true")
    val liked: Boolean,
    @field:Schema(description = "탈퇴한 면접관이면 null", example = "단단한 곰")
    val nickname: String?,
    @field:Schema(description = "탈퇴한 면접관이면 null", example = "1")
    val avatarId: Int?,
    @field:Schema(description = "이 면접관이 고른 키워드. 좋았던 점 먼저, 목록 순서")
    val keywords: List<ResultKeywordResponse>,
    @field:Schema(description = "한 줄 평. 쓰지 않았으면 null", example = "사례를 구체적으로 설명했어요.")
    val comment: String?,
)

@Schema(description = "면접 중 실시간으로 받은 질문 하나. questionId는 실시간 interview.state.currentQuestion.questionId와 같다")
data class ResultQuestionResponse(
    @field:Schema(description = "실시간 질문 ID (답변 녹음 매칭용 문자열)", example = "123")
    val questionId: String,
    @field:Schema(description = "질문 문구", example = "가장 어려웠던 장애 대응 경험을 설명해 주세요.")
    val text: String,
    val askedAt: Instant,
)

@Schema(description = "결과 봉투. 평가표를 낸 면접관만 interviewers에 담는다. 평가가 하나도 없으면 빈 배열이다")
data class ResultResponse(
    val room: ResultRoomResponse,
    @field:Schema(description = "결과가 열린 시각(피드백 도착). 면접관 전원 제출 시각과 면접 당일 24시 중 먼저 온 쪽")
    val resultOpenedAt: Instant,
    val interviewers: List<ResultInterviewerResponse>,
    @field:Schema(description = "면접 중 내가 받은 실시간 질문 목록 (출제 시각 순)")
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
                room =
                    ResultRoomResponse(
                        result.room.title,
                        result.room.startsAt,
                        result.room.scheduleType,
                        result.room.startedAt,
                        result.endedAt,
                        result.durationMinutes,
                    ),
                resultOpenedAt = result.resultOpenedAt,
                interviewers =
                    result.interviewers.map { interviewer ->
                        ResultInterviewerResponse(
                            interviewerId = interviewer.interviewerId,
                            liked = interviewer.liked,
                            nickname = interviewer.nickname,
                            avatarId = interviewer.avatarId,
                            keywords = interviewer.keywords.map { ResultKeywordResponse(it.name, it.label, it.group.name) },
                            comment = interviewer.comment,
                        )
                    },
                questions =
                    result.questions.map {
                        ResultQuestionResponse(
                            questionId = it.questionId.toString(),
                            text = it.text,
                            askedAt = it.askedAt,
                        )
                    },
                intervieweeCount = result.participation.interviewee,
                interviewerCount = result.participation.interviewer,
                ticketBalance = result.ticketBalance,
            )
    }
}
