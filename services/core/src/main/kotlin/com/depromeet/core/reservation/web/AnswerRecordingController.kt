package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.reservation.service.AnswerRecordingService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api/v1/reservations/{reservationId}/questions/{questionId}/recording")
class AnswerRecordingController(
    private val service: AnswerRecordingService,
    private val authorizationService: AuthorizationService,
) : AnswerRecordingApi {
    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    override fun start(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
        @PathVariable questionId: Long,
        @Valid @RequestBody request: StartRecordingRequest,
    ): RecordingStartResponse {
        val memberId = jwt.memberId()
        check(memberId)
        return RecordingStartResponse.from(
            service.start(
                memberId,
                reservationId,
                questionId,
                request.contentType!!,
                request.sizeBytes!!,
                request.durationSeconds!!,
            ),
        )
    }

    @PostMapping("/complete")
    override fun complete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable reservationId: Long,
        @PathVariable questionId: Long,
    ): RecordingResponse {
        val memberId = jwt.memberId()
        check(memberId)
        return RecordingResponse.from(service.complete(memberId, reservationId, questionId))
    }

    /** 남의 예약인지는 서비스가 404로 가린다 */
    private fun check(memberId: Long) =
        authorizationService.check(
            Permission.RECORDING_UPLOAD,
            AuthorizationContext(subjectId = memberId, resource = AuthorizationResource.Owned(memberId)),
        )
}
