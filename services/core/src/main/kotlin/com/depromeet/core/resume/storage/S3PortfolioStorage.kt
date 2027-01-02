package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.PortfolioStorageProperties
import com.depromeet.core.global.storage.PresignedDownload
import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.global.storage.S3Config
import com.depromeet.core.global.storage.S3ObjectStore
import com.depromeet.core.global.storage.StoredObject
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectRequest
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
    private val objects = S3ObjectStore(s3, storage.bucket, LoggerFactory.getLogger(javaClass))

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

    override fun inspect(objectKey: String): StoredObject? = objects.inspect(objectKey, PDF_MAGIC.size)

    override fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean = objects.copyIfUnchanged(from, to, etag)

    override fun deleteQuietly(objectKeys: Collection<String>) = objects.deleteQuietly(objectKeys)

    companion object {
        const val PDF_CONTENT_TYPE = "application/pdf"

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
