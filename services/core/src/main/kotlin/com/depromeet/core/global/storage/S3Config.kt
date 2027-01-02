package com.depromeet.core.global.storage

import com.depromeet.core.resume.storage.PortfolioProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import java.net.URI

/**
 * S3 클라이언트와 presigner. 두 빈은 주소가 다르다 (ADR-0044).
 * - [S3Client]: core가 S3를 직접 부르는 내부 주소 (`endpoint`)
 * - [S3Presigner]: 브라우저가 열 URL에 들어가는 공개 주소 (`publicEndpoint`, 없으면 `endpoint`)
 */
@Configuration
@EnableConfigurationProperties(PortfolioProperties::class, PortfolioStorageProperties::class)
class S3Config {
    @Bean
    fun s3Client(properties: PortfolioStorageProperties): S3Client =
        S3Client
            .builder()
            .region(Region.of(properties.region))
            .credentialsProvider(credentials(properties))
            .forcePathStyle(properties.pathStyle)
            .apply { properties.internalEndpointOrNull?.let { endpointOverride(URI.create(it)) } }
            .build()

    @Bean
    fun s3Presigner(properties: PortfolioStorageProperties): S3Presigner =
        S3Presigner
            .builder()
            .region(Region.of(properties.region))
            .credentialsProvider(credentials(properties))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(properties.pathStyle).build())
            .apply { properties.signingEndpointOrNull?.let { endpointOverride(URI.create(it)) } }
            .build()

    private fun credentials(properties: PortfolioStorageProperties): AwsCredentialsProvider =
        if (properties.hasStaticCredentials) {
            StaticCredentialsProvider.create(AwsBasicCredentials.create(properties.accessKey, properties.secretKey))
        } else {
            DefaultCredentialsProvider.builder().build()
        }
}
