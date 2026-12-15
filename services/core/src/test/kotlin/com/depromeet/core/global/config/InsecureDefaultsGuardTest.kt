package com.depromeet.core.global.config

import com.depromeet.core.interview.grpc.GrpcAuthProperties
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import

class InsecureDefaultsGuardTest {
    private val strongToken = "test-only-strong-grpc-token-0123456789abcdef"
    private val strongDbPassword = "test-only-strong-db-password-0123456789"
    private val strongSeedPassword = "test-only-strong-seed-password"

    private fun guard(
        tokens: List<String> = listOf(strongToken),
        dbPassword: String = strongDbPassword,
        seedPassword: String = strongSeedPassword,
    ) = InsecureDefaultsGuard(GrpcAuthProperties(tokens), dbPassword, seedPassword)

    @Test
    fun `공개된 기본값을 쓰지 않으면 통과한다`() {
        assertThatCode { guard().afterPropertiesSet() }.doesNotThrowAnyException()
    }

    @Test
    fun `gRPC 토큰에 공개된 기본값이 섞여 있으면 거부한다`() {
        assertThatThrownBy { guard(tokens = listOf(strongToken, "local-dev-token")).afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("AUTH_GRPC_TOKENS")
    }

    @Test
    fun `토큰 앞뒤 공백을 지워도 기본값이면 거부한다`() {
        assertThatThrownBy { guard(tokens = listOf(" local-dev-token ")).afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("AUTH_GRPC_TOKENS")
    }

    @Test
    fun `DB 비밀번호가 공개된 기본값이면 거부한다`() {
        assertThatThrownBy { guard(dbPassword = "core").afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("DB_PASSWORD")
    }

    @Test
    fun `시험 계정 비밀번호가 공개된 기본값이면 거부한다`() {
        assertThatThrownBy { guard(seedPassword = "1234").afterPropertiesSet() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("DEV_SEED_PASSWORD")
    }

    @Test
    fun `해당하는 항목을 모두 알려 주고 값은 적지 않는다`() {
        assertThatThrownBy {
            guard(tokens = listOf("local-dev-token"), dbPassword = "core", seedPassword = "1234").afterPropertiesSet()
        }.isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining("AUTH_GRPC_TOKENS")
            .hasMessageContaining("DB_PASSWORD")
            .hasMessageContaining("DEV_SEED_PASSWORD")
            .satisfies({ error ->
                assertThat(error.message).doesNotContain("local-dev-token", "1234")
            })
    }

    @Test
    fun `비어 있는 값은 기본값이 아니므로 통과한다`() {
        // 토큰이 비면 core가 모든 gRPC 호출을 거절하고, 시험 계정 비밀번호가 비면 시험 데이터를 넣지 않는다
        assertThatCode { guard(tokens = emptyList(), seedPassword = "").afterPropertiesSet() }
            .doesNotThrowAnyException()
    }

    @Configuration
    @EnableConfigurationProperties(GrpcAuthProperties::class)
    @Import(InsecureDefaultsGuard::class)
    class GuardTestConfig

    private val runner = ApplicationContextRunner().withUserConfiguration(GuardTestConfig::class.java)

    @Test
    fun `dev 프로필에서 기본값이면 컨텍스트가 뜨지 않는다`() {
        runner
            .withPropertyValues(
                "spring.profiles.active=dev",
                "auth.grpc.tokens=local-dev-token",
                "spring.datasource.password=core",
                "dev.seed.password=1234",
            ).run { context ->
                assertThat(context.startupFailure).isNotNull()
                val messages = generateSequence(context.startupFailure) { it.cause }.map { it.message ?: "" }.toList()
                assertThat(messages).anySatisfy { message ->
                    assertThat(message).contains("AUTH_GRPC_TOKENS", "DB_PASSWORD", "DEV_SEED_PASSWORD")
                }
            }
    }

    @Test
    fun `dev 프로필에서 안전한 값이면 컨텍스트가 뜬다`() {
        runner
            .withPropertyValues(
                "spring.profiles.active=dev",
                "auth.grpc.tokens=$strongToken",
                "spring.datasource.password=$strongDbPassword",
                "dev.seed.password=$strongSeedPassword",
            ).run { context ->
                assertThat(context).hasSingleBean(InsecureDefaultsGuard::class.java)
            }
    }

    @Test
    fun `local 프로필은 검사하지 않는다`() {
        runner
            .withPropertyValues(
                "spring.profiles.active=local",
                "auth.grpc.tokens=local-dev-token",
                "spring.datasource.password=core",
                "dev.seed.password=1234",
            ).run { context ->
                assertThat(context).hasNotFailed()
                assertThat(context).doesNotHaveBean(InsecureDefaultsGuard::class.java)
            }
    }
}
