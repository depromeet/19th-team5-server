package com.depromeet.core.auth.jwt

import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient

/**
 * AWS Secrets Manager의 시크릿에서 서명 키를 받아 메모리에만 둔다 (ADR-0010).
 * 오류 메시지에는 시크릿 이름과 이유만 싣고 값은 싣지 않는다.
 */
class SecretsManagerSigningKeySource(
    private val client: SecretsManagerClient,
    private val secretId: String,
    private val parser: SigningKeySecretParser = SigningKeySecretParser(),
) : SigningKeySource {
    override fun load(): SigningKeys {
        val secret =
            try {
                client.getSecretValue { it.secretId(secretId) }.secretString()
            } catch (e: SdkException) {
                throw IllegalStateException("서명 키 시크릿을 읽지 못했습니다: $secretId", e)
            } ?: throw IllegalStateException("서명 키 시크릿이 문자열이 아닙니다: $secretId")
        return try {
            parser.parse(secret)
        } catch (e: IllegalArgumentException) {
            throw IllegalStateException("서명 키 시크릿 형식이 잘못됐습니다: $secretId (${e.message})")
        }
    }
}
