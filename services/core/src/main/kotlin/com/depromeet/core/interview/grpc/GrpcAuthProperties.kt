package com.depromeet.core.interview.grpc

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * realtime이 gRPC 호출에 실어 보내는 공유 토큰 (ADR-0009). 교체할 때는 새 토큰과 옛 토큰을 함께 둔다.
 * 비어 있으면 모든 호출을 거절한다. 기본값을 두는 곳은 local 프로필(application.yml)뿐이다.
 */
@ConfigurationProperties("auth.grpc")
data class GrpcAuthProperties(
    val tokens: List<String> = emptyList(),
) {
    val validTokens: List<String> get() = tokens.map { it.trim() }.filter { it.isNotEmpty() }
}
