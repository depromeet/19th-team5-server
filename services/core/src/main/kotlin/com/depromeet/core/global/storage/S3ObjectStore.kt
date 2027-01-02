package com.depromeet.core.global.storage

import org.slf4j.Logger
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.Delete
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.model.S3Exception

/** 버킷 하나에 대한 확인, 복사, 삭제. 용도별 저장소가 쓴다. 모든 호출은 DB 트랜잭션과 잠금 밖에서 한다 */
class S3ObjectStore(
    private val s3: S3Client,
    private val bucket: String,
    /** 용도별 저장소의 로거. 로그에 어느 저장소의 일인지 남는다 */
    private val log: Logger,
) {
    /** 객체 크기와 앞 [headLength]바이트를 읽는다. 객체가 없거나, 읽는 도중 바뀌거나 지워지면 null */
    fun inspect(
        objectKey: String,
        headLength: Int,
    ): StoredObject? {
        val meta =
            try {
                s3.headObject { it.bucket(bucket).key(objectKey) }
            } catch (e: NoSuchKeyException) {
                return null
            } catch (e: S3Exception) {
                if (e.statusCode() == 404) return null else throw e
            }
        val size = meta.contentLength()
        val etag = meta.eTag()
        if (size == 0L) return StoredObject(0, ByteArray(0), etag)
        val head =
            try {
                s3
                    .getObjectAsBytes {
                        it
                            .bucket(bucket)
                            .key(objectKey)
                            .ifMatch(etag)
                            .range("bytes=0-${headLength - 1}")
                    }.asByteArray()
            } catch (e: S3Exception) {
                // 크기를 본 뒤 읽기 전에 객체가 바뀌었거나(412) 겹친 완료·삭제 요청이 지웠다(404)
                if (e.statusCode() == 412 || e.statusCode() == 404) return null else throw e
            }
        return StoredObject(size, head, etag)
    }

    /** [from]이 [etag]와 다르게 바뀌었거나 그 사이 지워졌으면 복사하지 않고 false다. [from]은 지우지 않는다 */
    fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean =
        try {
            s3.copyObject {
                it
                    .sourceBucket(bucket)
                    .sourceKey(from)
                    .copySourceIfMatch(etag)
                    .destinationBucket(bucket)
                    .destinationKey(to)
            }
            true
        } catch (e: S3Exception) {
            // 412는 검증한 뒤 바뀐 것, 404는 검증한 뒤 겹친 완료·삭제 요청이 원본을 지운 것이다
            if (e.statusCode() == 412 || e.statusCode() == 404) false else throw e
        }

    /** 없어도 성공이다. 실패하면(키별 실패 포함) 로그만 남기고 던지지 않는다 */
    fun deleteQuietly(objectKeys: Collection<String>) {
        if (objectKeys.isEmpty()) return
        objectKeys.chunked(DELETE_BATCH).forEach { keys ->
            try {
                val response =
                    s3.deleteObjects {
                        it.bucket(bucket).delete(
                            Delete
                                .builder()
                                .objects(keys.map { key -> ObjectIdentifier.builder().key(key).build() })
                                .quiet(true)
                                .build(),
                        )
                    }
                // 일부 키만 실패해도 HTTP 200이고 실패 목록은 응답 안에 있다. 행은 이미 지웠으니 남은 객체는 이 로그로만 찾는다
                response.errors().forEach { error ->
                    log.warn("객체를 지우지 못했습니다: bucket={}, key={}, code={}, message={}", bucket, error.key(), error.code(), error.message())
                }
            } catch (e: SdkException) {
                // 키에는 회원 ID와 UUID뿐이라 로그에 남겨도 서명이나 파일 이름이 새지 않는다
                log.warn("객체 {}개를 지우지 못했습니다: bucket={}, keys={}, error={}", keys.size, bucket, keys, e.message)
            }
        }
    }

    private companion object {
        const val DELETE_BATCH = 1000
    }
}
