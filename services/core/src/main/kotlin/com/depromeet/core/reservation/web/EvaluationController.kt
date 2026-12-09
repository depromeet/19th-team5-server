package com.depromeet.core.reservation.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.EvaluationService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 평가표 제출과 제출 현황. 설계: docs/design/evaluation.md.
 * 권한 판단(`evaluation:read`, `evaluation:submit`)은 방 참가 사실을 DB에서 읽어야 해서 [EvaluationService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/interview-rooms/{roomId}/evaluations")
class EvaluationController(
    private val service: EvaluationService,
) : EvaluationApi {
    @GetMapping
    override fun status(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
    ): EvaluationStatusResponse = EvaluationStatusResponse.from(service.status(jwt.memberId(), jwt.memberRoles(), roomId))

    @PostMapping
    override fun submit(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable roomId: Long,
        @Valid @RequestBody request: SubmitEvaluationRequest,
    ): ResponseEntity<SubmitEvaluationResponse> {
        val result = service.submit(jwt.memberId(), jwt.memberRoles(), roomId, request.toInput())
        return ResponseEntity.status(HttpStatus.CREATED).body(SubmitEvaluationResponse.from(result))
    }
}
