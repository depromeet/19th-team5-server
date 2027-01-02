package com.depromeet.core.reservation.storage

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

/** 로컬 S3에 녹음 버킷과 CORS를 만든다. 로컬 S3가 꺼져 있어도 core는 뜬다 */
@Component
@Profile("local")
@ConditionalOnProperty(name = ["portfolio.storage.init-bucket"], havingValue = "true", matchIfMissing = true)
class LocalRecordingBucketInitializer(
    private val s3: S3Client,
    private val storage: PortfolioStorageProperties,
    private val properties: RecordingProperties,
) : ApplicationRunner {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun run(args: ApplicationArguments) {
        try {
            ensureBucket(s3, properties.bucket, storage.corsAllowedOrigins)
        } catch (e: SdkException) {
            log.warn("로컬 S3에 녹음 버킷을 만들지 못했습니다: {}", e.message)
        }
    }
}
