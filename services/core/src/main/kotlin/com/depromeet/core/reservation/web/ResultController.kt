package com.depromeet.core.reservation.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.ResultService
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 면접자의 결과 봉투. 설계: docs/design/evaluation.md 「결과 봉투」.
 * 권한 판단(`feedback:read`)은 예약의 주인을 DB에서 읽은 뒤에 해야 해서 [ResultService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/reservations/{reservationId}/result")
class ResultController(
    private val service: ResultService,
) : ResultApi {
    @GetMapping
    override fun result(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
    ): ResultResponse = ResultResponse.from(service.result(jwt.memberId(), jwt.memberRoles(), reservationId))
}
