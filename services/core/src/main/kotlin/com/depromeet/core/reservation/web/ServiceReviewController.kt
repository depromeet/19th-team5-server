package com.depromeet.core.reservation.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.ServiceReviewService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 서비스 평가 제출. 설계: docs/design/service-review.md */
@RestController
@RequestMapping("/api/v1/service-reviews")
class ServiceReviewController(
    private val service: ServiceReviewService,
) : ServiceReviewApi {
    @PostMapping
    override fun submit(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: SubmitServiceReviewRequest,
    ): ResponseEntity<Void> {
        service.submit(jwt.memberId(), jwt.memberRoles(), request.rating!!.intValueExact(), request.comment)
        return ResponseEntity.status(HttpStatus.CREATED).build()
    }
}
