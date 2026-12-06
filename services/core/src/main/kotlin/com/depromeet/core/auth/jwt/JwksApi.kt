package com.depromeet.core.auth.jwt

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity

/** [JwksController]의 API 문서 */
@Tag(name = "서버 간", description = "다른 서버가 부르는 API. 프론트는 쓰지 않는다")
interface JwksApi {
    @Operation(
        summary = "공개키 목록 (JWK Set, RFC 7517)",
        description = "realtime이 WebSocket 티켓 서명을 검증할 때 받아 간다. `Cache-Control: max-age=300`",
    )
    fun jwks(): ResponseEntity<Map<String, Any>>
}
