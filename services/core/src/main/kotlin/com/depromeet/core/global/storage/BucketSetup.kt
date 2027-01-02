package com.depromeet.core.global.storage

import org.slf4j.LoggerFactory
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CORSConfiguration
import software.amazon.awssdk.services.s3.model.CORSRule
import software.amazon.awssdk.services.s3.model.S3Exception

/** 로컬·테스트용. 버킷이 없으면 만들고, 허용 origin이 있으면 CORS를 설정한다. 여러 번 불러도 같다 */
fun ensureBucket(
    s3: S3Client,
    bucket: String,
    corsAllowedOrigins: List<String>,
) {
    val exists =
        try {
            s3.headBucket { it.bucket(bucket) }
            true
        } catch (e: S3Exception) {
            if (e.statusCode() == 404) false else throw e
        }
    if (!exists) {
        s3.createBucket { it.bucket(bucket) }
        LoggerFactory.getLogger("com.depromeet.core.global.storage").info("로컬 S3 버킷 {}을 만들었습니다.", bucket)
    }
    if (corsAllowedOrigins.isNotEmpty()) {
        s3.putBucketCors {
            it.bucket(bucket).corsConfiguration(
                CORSConfiguration
                    .builder()
                    .corsRules(
                        CORSRule
                            .builder()
                            .allowedOrigins(corsAllowedOrigins)
                            .allowedMethods("PUT", "GET")
                            .allowedHeaders("*")
                            .exposeHeaders("ETag")
                            .maxAgeSeconds(3000)
                            .build(),
                    ).build(),
            )
        }
    }
}
