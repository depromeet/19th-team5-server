package com.depromeet.core.auth.jwt

import com.nimbusds.jose.jwk.RSAKey
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Import
import software.amazon.awssdk.core.exception.SdkClientException
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueRequest
import software.amazon.awssdk.services.secretsmanager.model.GetSecretValueResponse
import java.util.Base64

class SecretsManagerSigningKeySourceTest {
    private val secretId = "moing/dev/jwt-signing"

    /** 실제 AWS를 부르지 않는 가짜 클라이언트. 받은 요청을 기록한다 */
    private class FakeClient(
        private val respond: (GetSecretValueRequest) -> GetSecretValueResponse,
    ) : SecretsManagerClient {
        val requests = mutableListOf<GetSecretValueRequest>()

        override fun serviceName(): String = "secretsmanager"

        override fun close() {}

        override fun getSecretValue(request: GetSecretValueRequest): GetSecretValueResponse {
            requests += request
            return respond(request)
        }
    }

    @Test
    fun `지정한 시크릿을 읽어 서명 키를 만든다`() {
        val key = TestKeys.rsa("2026-12-key1")
        val client = FakeClient { GetSecretValueResponse.builder().secretString(secretJson(key)).build() }

        val keys = SecretsManagerSigningKeySource(client, secretId).load()

        assertThat(client.requests.map { it.secretId() }).containsExactly(secretId)
        assertThat(keys.signing.keyID).isEqualTo("2026-12-key1")
    }

    @Test
    fun `AWS 호출이 실패하면 시크릿 이름과 함께 알린다`() {
        val client = FakeClient { throw SdkClientException.create("no credentials") }

        assertThatThrownBy { SecretsManagerSigningKeySource(client, secretId).load() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining(secretId)
    }

    @Test
    fun `문자열이 아닌 바이너리 시크릿은 거부한다`() {
        val client = FakeClient { GetSecretValueResponse.builder().build() }

        assertThatThrownBy { SecretsManagerSigningKeySource(client, secretId).load() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining(secretId)
    }

    @Test
    fun `형식이 잘못되면 시크릿 이름과 이유를 알리고 값은 싣지 않는다`() {
        val client =
            FakeClient { GetSecretValueResponse.builder().secretString("""{"keys":[],"leak":"VALUE-THAT-MUST-NOT-LEAK"}""").build() }

        assertThatThrownBy { SecretsManagerSigningKeySource(client, secretId).load() }
            .isInstanceOf(IllegalStateException::class.java)
            .hasMessageContaining(secretId)
            .hasMessageContaining("signing_kid")
            .satisfies({ error -> assertThat(error.message).doesNotContain("VALUE-THAT-MUST-NOT-LEAK") })
    }

    @Configuration
    @EnableConfigurationProperties(SigningKeyProperties::class)
    @Import(SecretsManagerSigningKeyConfig::class, EphemeralSigningKeySource::class)
    class SelectionTestConfig

    private val runner = ApplicationContextRunner().withUserConfiguration(SelectionTestConfig::class.java)

    @Test
    fun `속성이 없으면 임시 키 소스가 뜬다`() {
        runner.withPropertyValues("spring.profiles.active=dev").run { context ->
            assertThat(
                context.getBeansOfType(SigningKeySource::class.java).values,
            ).singleElement().isInstanceOf(EphemeralSigningKeySource::class.java)
        }
    }

    @Test
    fun `source가 secretsmanager면 Secrets Manager 소스만 뜬다`() {
        runner
            .withPropertyValues(
                "spring.profiles.active=dev",
                "auth.jwt.signing-key.source=secretsmanager",
                "auth.jwt.signing-key.secret-id=$secretId",
                "auth.jwt.signing-key.region=ap-southeast-2",
            ).run { context ->
                assertThat(context.getBeansOfType(SigningKeySource::class.java).values)
                    .singleElement()
                    .isInstanceOf(SecretsManagerSigningKeySource::class.java)
            }
    }

    @Test
    fun `local이 아닌 프로필에서도 secretsmanager를 고르면 쓸 수 있다`() {
        runner
            .withPropertyValues(
                "spring.profiles.active=prod",
                "auth.jwt.signing-key.source=secretsmanager",
                "auth.jwt.signing-key.secret-id=$secretId",
                "auth.jwt.signing-key.region=ap-southeast-2",
            ).run { context ->
                assertThat(context.getBeansOfType(SigningKeySource::class.java).values)
                    .singleElement()
                    .isInstanceOf(SecretsManagerSigningKeySource::class.java)
            }
    }

    @Test
    fun `secretsmanager인데 secret-id나 region이 비면 컨텍스트가 뜨지 않는다`() {
        runner
            .withPropertyValues("auth.jwt.signing-key.source=secretsmanager", "auth.jwt.signing-key.region=ap-southeast-2")
            .run { context -> assertThat(context.startupFailure).isNotNull() }
        runner
            .withPropertyValues("auth.jwt.signing-key.source=secretsmanager", "auth.jwt.signing-key.secret-id=$secretId")
            .run { context -> assertThat(context.startupFailure).isNotNull() }
    }

    @Test
    fun `액세스 키와 시크릿 키는 함께 줘야 한다`() {
        runner
            .withPropertyValues(*secretsManagerProps, "auth.jwt.signing-key.access-key=AKIAEXAMPLE")
            .run { context -> assertThat(context.startupFailure).isNotNull() }
        runner
            .withPropertyValues(*secretsManagerProps, "auth.jwt.signing-key.secret-key=example")
            .run { context -> assertThat(context.startupFailure).isNotNull() }
    }

    @Test
    fun `액세스 키와 시크릿 키를 함께 주면 뜨고 로그용 문자열에 시크릿 키가 없다`() {
        runner
            .withPropertyValues(
                *secretsManagerProps,
                "auth.jwt.signing-key.access-key=AKIAEXAMPLE",
                "auth.jwt.signing-key.secret-key=SECRET-MUST-NOT-PRINT",
            ).run { context ->
                assertThat(context.getBeansOfType(SigningKeySource::class.java).values).singleElement()
                assertThat(context.getBean(SigningKeyProperties::class.java).toString()).doesNotContain("SECRET-MUST-NOT-PRINT")
            }
    }

    private val secretsManagerProps =
        arrayOf(
            "auth.jwt.signing-key.source=secretsmanager",
            "auth.jwt.signing-key.secret-id=$secretId",
            "auth.jwt.signing-key.region=ap-southeast-2",
        )

    private fun secretJson(key: RSAKey): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.toRSAPrivateKey().encoded)
        val pem = "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----".replace("\n", "\\n")
        return """{"signing_kid":"${key.keyID}","keys":[{"kid":"${key.keyID}","pem":"$pem"}]}"""
    }
}
