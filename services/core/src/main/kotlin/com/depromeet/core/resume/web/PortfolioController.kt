package com.depromeet.core.resume.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.resume.service.PortfolioService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

/** 내 포트폴리오. URL에 회원 ID를 받지 않고 토큰의 `sub`만 쓴다. 설계: docs/design/resume.md 「포트폴리오」 */
@RestController
@RequestMapping("/api/v1/members/me/portfolios")
class PortfolioController(
    private val portfolioService: PortfolioService,
    private val authorizationService: AuthorizationService,
) : PortfolioApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): PortfolioListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_READ, readContext(memberId))
        return PortfolioListResponse(portfolioService.list(memberId).map(PortfolioResponse::from))
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun start(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: StartPortfolioRequest,
    ): PortfolioStartResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, writeContext(memberId))
        return PortfolioStartResponse.from(portfolioService.start(memberId, request.fileName!!, request.sizeBytes!!))
    }

    @PostMapping("/{portfolioId}/complete")
    override fun complete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable portfolioId: Long,
    ): PortfolioResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, writeContext(memberId))
        return PortfolioResponse.from(portfolioService.complete(memberId, portfolioId))
    }

    @GetMapping("/{portfolioId}/file")
    override fun file(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable portfolioId: Long,
    ): PortfolioFileResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_READ, readContext(memberId))
        return PortfolioFileResponse.from(portfolioService.fileLink(memberId, portfolioId))
    }

    @DeleteMapping("/{portfolioId}")
    override fun delete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable portfolioId: Long,
    ): ResponseEntity<Void> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESUME_WRITE, writeContext(memberId))
        portfolioService.delete(memberId, portfolioId)
        return ResponseEntity.noContent().build()
    }

    private fun readContext(memberId: Long) =
        AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Resume(ownerId = memberId))

    private fun writeContext(memberId: Long) = AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Owned(memberId))
}
