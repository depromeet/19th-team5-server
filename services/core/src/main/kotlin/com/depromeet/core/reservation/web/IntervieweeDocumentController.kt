package com.depromeet.core.reservation.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.IntervieweeDocumentService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 면접관의 면접자 서류 열람. 설계: docs/design/evaluation.md 「서류 열람」.
 * 권한 판단(`resume:read`)은 방 참가 사실을 DB에서 읽어야 해서 [IntervieweeDocumentService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/interview-rooms/{roomId}/interviewees")
class IntervieweeDocumentController(
    private val service: IntervieweeDocumentService,
) : IntervieweeDocumentApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): IntervieweeDocumentListResponse =
        IntervieweeDocumentListResponse(service.list(jwt.memberId(), jwt.memberRoles(), roomId).map(IntervieweeDocumentResponse::from))
}
