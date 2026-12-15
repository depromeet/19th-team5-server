package com.depromeet.core.auth.jwt

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient

/** `auth.jwt.signing-key.source=secretsmanager`일 때만 켜진다. 액세스 키를 설정하면 그 키로, 비우면 AWS 기본 체인(환경 변수, 프로필, 역할)으로 읽는다. */
@Configuration
@EnableConfigurationProperties(SigningKeyProperties::class)
@ConditionalOnProperty(prefix = "auth.jwt.signing-key", name = ["source"], havingValue = SigningKeyProperties.SOURCE_SECRETS_MANAGER)
class SecretsManagerSigningKeyConfig {
    @Bean
    fun signingKeySource(properties: SigningKeyProperties): SigningKeySource {
        require(properties.secretId.isNotBlank()) { "auth.jwt.signing-key.secret-id가 비어 있습니다." }
        require(properties.region.isNotBlank()) { "auth.jwt.signing-key.region이 비어 있습니다." }
        require(properties.accessKey.isBlank() == properties.secretKey.isBlank()) {
            "auth.jwt.signing-key.access-key와 secret-key는 함께 주거나 함께 비워야 합니다."
        }
        val credentials: AwsCredentialsProvider =
            if (properties.accessKey.isBlank()) {
                DefaultCredentialsProvider.builder().build()
            } else {
                StaticCredentialsProvider.create(AwsBasicCredentials.create(properties.accessKey, properties.secretKey))
            }
        val client =
            SecretsManagerClient
                .builder()
                .region(Region.of(properties.region))
                .credentialsProvider(credentials)
                .build()
        return SecretsManagerSigningKeySource(client, properties.secretId)
    }
}
