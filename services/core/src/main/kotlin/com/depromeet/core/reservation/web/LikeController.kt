package com.depromeet.core.reservation.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.LikeService
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 면접관 좋아요 보내기·거두기. 설계: docs/design/like.md.
 * 권한 판단(`like:give`)은 방 참가 사실을 DB에서 읽어야 해서 [LikeService]가 한다.
 */
@RestController
@RequestMapping("/api/v1/reservations/{reservationId}/likes/{interviewerId}")
class LikeController(
    private val service: LikeService,
) : LikeApi {
    @PutMapping
    override fun give(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
        @PathVariable interviewerId: Long,
    ): ResponseEntity<Void> {
        service.give(jwt.memberId(), jwt.memberRoles(), reservationId, interviewerId)
        return ResponseEntity.noContent().build()
    }

    @DeleteMapping
    override fun withdraw(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
        @PathVariable interviewerId: Long,
    ): ResponseEntity<Void> {
        service.withdraw(jwt.memberId(), jwt.memberRoles(), reservationId, interviewerId)
        return ResponseEntity.noContent().build()
    }
}
