package com.depromeet.core.interview.grpc

import io.grpc.Metadata
import io.grpc.ServerCall
import io.grpc.ServerCallHandler
import io.grpc.ServerInterceptor
import io.grpc.Status
import org.slf4j.LoggerFactory
import org.springframework.grpc.server.GlobalServerInterceptor
import org.springframework.stereotype.Component
import java.security.MessageDigest

/**
 * 모든 gRPC 호출의 `authorization: Bearer <공유 토큰>`을 확인한다 (ADR-0009, docs/design/core-grpc.md).
 * 전역 인터셉터라서 서비스를 더해도 토큰 없이 열리지 않는다.
 */
@Component
@GlobalServerInterceptor
class ServiceTokenInterceptor(
    properties: GrpcAuthProperties,
) : ServerInterceptor {
    private val tokens: List<ByteArray> = properties.validTokens.map { it.toByteArray(Charsets.UTF_8) }

    override fun <ReqT, RespT> interceptCall(
        call: ServerCall<ReqT, RespT>,
        headers: Metadata,
        next: ServerCallHandler<ReqT, RespT>,
    ): ServerCall.Listener<ReqT> {
        if (!isAuthorized(headers.get(AUTHORIZATION))) {
            log.warn("gRPC 호출을 거절한다: 토큰이 없거나 맞지 않는다 (method={})", call.methodDescriptor.fullMethodName)
            call.close(Status.UNAUTHENTICATED.withDescription("invalid service token"), Metadata())
            return object : ServerCall.Listener<ReqT>() {}
        }
        return next.startCall(call, headers)
    }

    private fun isAuthorized(header: String?): Boolean {
        val presented = header?.takeIf { it.startsWith(BEARER) }?.substring(BEARER.length)?.toByteArray(Charsets.UTF_8) ?: return false
        // 어느 토큰에서 맞았는지로 걸리는 시간이 달라지지 않도록 목록 전체를 끝까지 비교한다
        var matched = false
        for (token in tokens) {
            if (MessageDigest.isEqual(token, presented)) matched = true
        }
        return matched
    }

    private companion object {
        const val BEARER = "Bearer "
        val AUTHORIZATION: Metadata.Key<String> = Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER)
        val log = LoggerFactory.getLogger(ServiceTokenInterceptor::class.java)
    }
}
