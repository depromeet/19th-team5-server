package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.QuestionArchiveService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** 내 질문 보관함. 설계: docs/design/question.md 「내 질문 보관함」. 본인 질문만 읽으므로 라우트에서 역할만 본다 */
@RestController
@RequestMapping("/api/v1/members/me/questions")
class QuestionArchiveController(
    private val service: QuestionArchiveService,
    private val authorizationService: AuthorizationService,
) : QuestionArchiveApi {
    @GetMapping
    override fun archive(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(defaultValue = "${QuestionArchiveService.DEFAULT_MONTHS}") months: Int,
    ): QuestionArchiveResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.QUESTION_ARCHIVE, AuthorizationContext(memberId, jwt.memberRoles()))
        return QuestionArchiveResponse.from(service.archive(memberId, months))
    }
}
