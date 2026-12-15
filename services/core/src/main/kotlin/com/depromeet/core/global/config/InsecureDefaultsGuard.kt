package com.depromeet.core.global.config

import com.depromeet.core.interview.grpc.GrpcAuthProperties
import org.springframework.beans.factory.InitializingBean
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component

/**
 * 공개 레포에 적힌 기본값으로 `local` 밖에서 켜지는 것을 막는다.
 *
 * compose.yaml은 `.env`에 값이 없으면 `${DB_PASSWORD:-core}`처럼 기본값을 쓴다. 서버 `.env`에서 한 줄을 빠뜨리면
 * 실패하지 않고 누구나 아는 값으로 뜨므로, `dev` 같은 `local`이 아닌 프로필에서는 이 값이면 기동을 거부한다.
 *
 * - 검사하는 것: gRPC 공유 토큰, DB 비밀번호, 시험 계정 비밀번호
 * - 검사하지 않는 것: 빈 값. 토큰이 비면 core가 모든 gRPC 호출을 거절하고, 시험 계정 비밀번호가 비면 시험 데이터를 넣지 않는다
 * - S3 키도 검사하지 않는다. `dev`가 컨테이너 안 SeaweedFS를 쓸 수 있어 더미 키가 정상일 수 있다 (DEPLOY.md "S3")
 * - 로그에는 항목 이름만 적고 값은 적지 않는다
 */
@Component
@Profile("!local")
class InsecureDefaultsGuard(
    private val grpcAuth: GrpcAuthProperties,
    @Value("\${spring.datasource.password:}") private val dbPassword: String,
    @Value("\${dev.seed.password:}") private val seedPassword: String,
) : InitializingBean {
    override fun afterPropertiesSet() {
        val weak =
            buildList {
                if (grpcAuth.validTokens.any { it == WEAK_GRPC_TOKEN }) add("REALTIME_CORE_TOKEN(AUTH_GRPC_TOKENS)")
                if (dbPassword == WEAK_DB_PASSWORD) add("DB_PASSWORD")
                if (seedPassword == WEAK_SEED_PASSWORD) add("DEV_SEED_PASSWORD")
            }
        check(weak.isEmpty()) {
            "공개 레포에 적힌 기본값을 쓰고 있어 core를 켜지 않습니다: ${weak.joinToString(", ")}. " +
                "서버 .env에 새 값을 넣으세요 (DEPLOY.md \"4. 코드와 .env\")."
        }
    }

    private companion object {
        // compose.yaml과 application.yml의 local 블록에 적힌 기본값
        const val WEAK_GRPC_TOKEN = "local-dev-token"
        const val WEAK_DB_PASSWORD = "core"
        const val WEAK_SEED_PASSWORD = "1234"
    }
}
