package com.depromeet.core.reservation.web

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.InterviewQuestionService
import jakarta.validation.Valid
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 면접관의 면접자별 준비 질문. 설계: docs/design/question.md.
 * 권한 판단(`question:read`, `question:write`)은 방 참가 사실을 DB에서 읽어야 해서 [InterviewQuestionService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/interview-rooms/{roomId}/interviewees/{intervieweeId}/questions")
class InterviewQuestionController(
    private val service: InterviewQuestionService,
) : InterviewQuestionApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
        @PathVariable intervieweeId: Long,
    ): QuestionListResponse = QuestionListResponse.from(service.list(jwt.memberId(), jwt.memberRoles(), roomId, intervieweeId))

    @PutMapping
    override fun save(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
        @PathVariable intervieweeId: Long,
        @Valid @RequestBody request: SaveQuestionsRequest,
    ): QuestionListResponse {
        val inputs = request.toInputs() ?: throw BusinessException(ErrorCode.INVALID_REQUEST)
        return QuestionListResponse.from(service.replace(jwt.memberId(), jwt.memberRoles(), roomId, intervieweeId, inputs))
    }
}
