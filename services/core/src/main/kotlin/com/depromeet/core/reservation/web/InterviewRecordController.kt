package com.depromeet.core.reservation.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.reservation.service.InterviewRecordService
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

/** 마이페이지 면접 기록. 설계: docs/design/interview-record.md */
@Tag(name = "면접 기록", description = "내가 출석한 면접의 목록. 본인 것만 본다")
@RestController
@RequestMapping("/api/v1/members/me/interview-records")
class InterviewRecordController(
    private val service: InterviewRecordService,
    private val authorizationService: AuthorizationService,
) {
    @Operation(
        summary = "내 면접 기록 목록",
        description =
            "출석한(`ATTENDED`) 예약을 방 시작 시각 최신순으로 준다. `months`는 최근 몇 개월인지(1~12, 기본 3)이고 범위 밖이면 400이다. " +
                "면접자 기록의 키워드는 결과가 열린 뒤(`resultOpen`)에만 채워진다. 답변 녹음은 서버에 없어 이 응답에 없다",
    )
    @GetMapping
    fun list(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestParam(defaultValue = "${InterviewRecordService.DEFAULT_MONTHS}") months: Int,
    ): InterviewRecordListResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.RESERVATION_READ, AuthorizationContext(memberId, jwt.memberRoles()))
        return InterviewRecordListResponse(service.list(memberId, months).map(InterviewRecordResponse::from))
    }
}
