package com.depromeet.core.resume.storage

import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import software.amazon.awssdk.core.exception.SdkException
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.Delete
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.NoSuchKeyException
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest
import java.net.URLEncoder
import java.time.Duration

/** S3(로컬은 SeaweedFS) 구현. 클라이언트는 내부 주소, presigner는 공개 주소를 쓴다 ([S3Config]) */
@Component
class S3PortfolioStorage(
    private val s3: S3Client,
    private val presigner: S3Presigner,
    private val properties: PortfolioProperties,
    private val storage: PortfolioStorageProperties,
) : PortfolioStorage {
    private val log = LoggerFactory.getLogger(javaClass)

    override fun presignUpload(
        objectKey: String,
        sizeBytes: Long,
    ): PresignedUpload {
        val presigned =
            presigner.presignPutObject(
                PutObjectPresignRequest
                    .builder()
                    .signatureDuration(properties.uploadUrlTtl)
                    .putObjectRequest(
                        PutObjectRequest
                            .builder()
                            .bucket(storage.bucket)
                            .key(objectKey)
                            .contentType(PDF_CONTENT_TYPE)
                            .contentLength(sizeBytes)
                            .build(),
                    ).build(),
            )
        return PresignedUpload(
            url = presigned.url().toString(),
            method = "PUT",
            headers = mapOf("Content-Type" to PDF_CONTENT_TYPE),
            expiresAt = presigned.expiration(),
        )
    }

    override fun presignDownload(
        objectKey: String,
        fileName: String,
        ttl: Duration?,
    ): PresignedDownload {
        val presigned =
            presigner.presignGetObject(
                GetObjectPresignRequest
                    .builder()
                    .signatureDuration(ttl ?: properties.downloadUrlTtl)
                    .getObjectRequest(
                        GetObjectRequest
                            .builder()
                            .bucket(storage.bucket)
                            .key(objectKey)
                            .responseContentType(PDF_CONTENT_TYPE)
                            .responseContentDisposition(contentDisposition(fileName))
                            .build(),
                    ).build(),
            )
        return PresignedDownload(presigned.url().toString(), presigned.expiration())
    }

    override fun inspect(objectKey: String): StoredObject? {
        val meta =
            try {
                s3.headObject { it.bucket(storage.bucket).key(objectKey) }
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
                            .bucket(storage.bucket)
                            .key(objectKey)
                            .ifMatch(etag)
                            .range("bytes=0-${StoredObject.PDF_MAGIC.size - 1}")
                    }.asByteArray()
            } catch (e: S3Exception) {
                // 크기를 본 뒤 읽기 전에 객체가 바뀌었거나(412) 겹친 완료·삭제 요청이 지웠다(404)
                if (e.statusCode() == 412 || e.statusCode() == 404) return null else throw e
            }
        return StoredObject(size, head, etag)
    }

    override fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean =
        try {
            s3.copyObject {
                it
                    .sourceBucket(storage.bucket)
                    .sourceKey(from)
                    .copySourceIfMatch(etag)
                    .destinationBucket(storage.bucket)
                    .destinationKey(to)
            }
            true
        } catch (e: S3Exception) {
            // 412는 검증한 뒤 바뀐 것, 404는 검증한 뒤 겹친 완료·삭제 요청이 원본을 지운 것이다
            if (e.statusCode() == 412 || e.statusCode() == 404) false else throw e
        }

    override fun deleteQuietly(objectKeys: Collection<String>) {
        if (objectKeys.isEmpty()) return
        objectKeys.chunked(DELETE_BATCH).forEach { keys ->
            try {
                val response =
                    s3.deleteObjects {
                        it.bucket(storage.bucket).delete(
                            Delete
                                .builder()
                                .objects(keys.map { key -> ObjectIdentifier.builder().key(key).build() })
                                .quiet(true)
                                .build(),
                        )
                    }
                // 일부 키만 실패해도 HTTP 200이고 실패 목록은 응답 안에 있다. 행은 이미 지웠으니 남은 객체는 이 로그로만 찾는다
                response.errors().forEach { error ->
                    log.warn("포트폴리오 객체를 지우지 못했습니다: key={}, code={}, message={}", error.key(), error.code(), error.message())
                }
            } catch (e: SdkException) {
                // 키에는 회원 ID와 UUID뿐이라 로그에 남겨도 서명이나 파일 이름이 새지 않는다
                log.warn("포트폴리오 객체 {}개를 지우지 못했습니다: keys={}, error={}", keys.size, keys, e.message)
            }
        }
    }

    companion object {
        const val PDF_CONTENT_TYPE = "application/pdf"
        private const val DELETE_BATCH = 1000

        /** RFC 5987 `filename*`. 한글 이름이 그대로 보이고, 따옴표·줄바꿈이 헤더를 깨뜨리지 못한다 */
        fun contentDisposition(fileName: String): String {
            val encoded =
                URLEncoder
                    .encode(fileName, Charsets.UTF_8)
                    .replace("+", "%20")
                    .replace("*", "%2A")
            return "inline; filename*=UTF-8''$encoded"
        }
    }
}
