package com.depromeet.core.reservation.storage

import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.global.storage.S3ObjectStore
import com.depromeet.core.global.storage.StoredObject
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest

@Component
@EnableConfigurationProperties(RecordingProperties::class)
class S3RecordingStorage(
    s3: S3Client,
    private val presigner: S3Presigner,
    private val properties: RecordingProperties,
) : RecordingStorage {
    private val objects = S3ObjectStore(s3, properties.bucket, LoggerFactory.getLogger(javaClass))

    override fun presignUpload(
        objectKey: String,
        contentType: String,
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
                            .bucket(properties.bucket)
                            .key(objectKey)
                            .contentType(contentType)
                            .contentLength(sizeBytes)
                            .build(),
                    ).build(),
            )
        return PresignedUpload(presigned.url().toString(), "PUT", mapOf("Content-Type" to contentType), presigned.expiration())
    }

    override fun inspect(objectKey: String): StoredObject? = objects.inspect(objectKey, HEAD_LENGTH)

    override fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean = objects.copyIfUnchanged(from, to, etag)

    override fun deleteQuietly(objectKeys: Collection<String>) = objects.deleteQuietly(objectKeys)

    private companion object {
        const val HEAD_LENGTH = 12
    }
}
