package com.depromeet.core.lobby.web

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [LobbyChatController]의 API 문서. 설계: docs/design/lobby.md */
@Tag(name = "로비", description = "3D 로비 전체 통합 월드 채팅 이력 조회")
interface LobbyChatApi {
    @Operation(
        summary = "월드 채팅 최근 이력 조회",
        description =
            "30일 보관 기간 안의 최근 월드 채팅 최대 50건을 시간 오름차순으로 돌려준다 (LOB-04, LOB-06, LOB-07). " +
                "이용 제한 회원도 조회할 수 있고, 탈퇴한 회원의 발신자 닉네임은 \"탈퇴한 사용자\"로 표시된다 (MEM-13).",
    )
    @ApiResponse(responseCode = "200", description = "최근 메시지 목록 (없으면 빈 배열)")
    fun recentMessages(jwt: Jwt): LobbyChatMessagesResponse
}
