package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.PortfolioStorageProperties
import com.depromeet.core.global.storage.ensureBucket
import org.slf4j.LoggerFactory
import org.springframework.boot.ApplicationArguments
import org.springframework.boot.ApplicationRunner
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client

/**
 * 로컬 S3(SeaweedFS)에 포트폴리오 버킷과 CORS를 만든다 (ADR-0045). `local` 프로필에서만 뜬다.
 * 이미 있으면 그대로 두고 CORS만 설정값으로 다시 맞춘다. 로컬 S3가 꺼져 있어도 core는 뜬다(포트폴리오 API만 실패한다).
 * 끄려면 `portfolio.storage.init-bucket=false`. 운영 버킷은 인프라에서 만든다.
 */
@Component
@Profile("local")
@ConditionalOnProperty(name = ["portfolio.storage.init-bucket"], havingValue = "true", matchIfMissing = true)
class LocalPortfolioBucketInitializer(
    private val s3: S3Client,
    private val properties: PortfolioStorageProperties,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        try {
            ensure()
        } catch (e: SdkException) {
            log.warn("로컬 S3({})에 연결하지 못해 버킷을 만들지 못했습니다. 포트폴리오 API는 S3가 뜬 뒤에 동작합니다: {}", properties.internalEndpointOrNull, e.message)
        }
    }

    /** 버킷이 없으면 만들고, 허용 origin이 있으면 CORS를 설정한다. 여러 번 불러도 같다 */
    fun ensure() = ensureBucket(s3, properties.bucket, properties.corsAllowedOrigins)
}
