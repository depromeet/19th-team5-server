package com.depromeet.core.auth.jwt

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * 서명 키를 어디서 가져올지 (ADR-0010).
 *
 * @property source `ephemeral`(기본값, `local`·`dev` 프로필의 임시 키) 또는 `secretsmanager`
 * @property secretId `secretsmanager`일 때 읽을 시크릿 이름. 값이 아니라 이름이다
 * @property region `secretsmanager`일 때 시크릿이 있는 AWS 리전
 * @property accessKey 시크릿을 읽는 IAM 사용자의 액세스 키 ID. 비우면 AWS 기본 체인(환경 변수, 프로필, 역할)을 쓴다
 * @property secretKey 위 키의 시크릿. `accessKey`와 함께 주거나 함께 비운다
 */
@ConfigurationProperties("auth.jwt.signing-key")
data class SigningKeyProperties(
    val source: String = SOURCE_EPHEMERAL,
    val secretId: String = "",
    val region: String = "",
    val accessKey: String = "",
    val secretKey: String = "",
) {
    /** 시크릿 키가 로그에 찍히지 않게 가린다 */
    override fun toString(): String = "SigningKeyProperties(source=$source, secretId=$secretId, region=$region)"

    companion object {
        const val SOURCE_EPHEMERAL = "ephemeral"
        const val SOURCE_SECRETS_MANAGER = "secretsmanager"
    }
}
