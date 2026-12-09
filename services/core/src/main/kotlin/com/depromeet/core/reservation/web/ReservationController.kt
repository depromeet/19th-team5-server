package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.service.ReservationService
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.net.URI

/**
 * 예약·내 예약·예약 취소. 설계: docs/design/reservation.md 「예약과 면접권」.
 * 라우트 권한은 `MEMBER` 역할만 본다. 나머지 판단과 에러 코드는 [ReservationService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/reservations")
class ReservationController(
    private val service: ReservationService,
    private val authorizationService: AuthorizationService,
) : ReservationApi {
    @PostMapping
    override fun create(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: CreateReservationRequest,
    ): ResponseEntity<ReservationResponse> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESERVATION_CREATE, AuthorizationContext(memberId, jwt.memberRoles()))
        val response = ReservationResponse.from(service.create(memberId, request.roomId!!, request.role!!))
        return ResponseEntity.created(URI.create("/api/v1/reservations/${response.id}")).body(response)
    }

    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(required = false) status: ReservationStatus?,
    ): ReservationListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESERVATION_READ, AuthorizationContext(memberId, jwt.memberRoles()))
        return ReservationListResponse(service.list(memberId, status).map(ReservationResponse::from))
    }

    @GetMapping("/{reservationId}")
    override fun detail(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
    ): ReservationResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESERVATION_READ, AuthorizationContext(memberId, jwt.memberRoles()))
        return ReservationResponse.from(service.detail(memberId, reservationId))
    }

    @DeleteMapping("/{reservationId}")
    override fun cancel(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
    ): ResponseEntity<Void> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESERVATION_CANCEL, AuthorizationContext(memberId, jwt.memberRoles()))
        service.cancel(memberId, reservationId)
        return ResponseEntity.noContent().build()
    }
}
