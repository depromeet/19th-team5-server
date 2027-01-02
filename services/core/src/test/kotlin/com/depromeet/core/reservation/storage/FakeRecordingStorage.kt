package com.depromeet.core.reservation.storage

import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.global.storage.StoredObject
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** 메모리에 객체를 두는 녹음 저장소. 실제 S3 동작은 AnswerRecordingApiTest가 본다 */
class FakeRecordingStorage : RecordingStorage {
    val objects = ConcurrentHashMap<String, ByteArray>()

    /** 복사가 끝난 직후에 끼어들어 볼 것이 있을 때 */
    @Volatile var afterCopy: (() -> Unit)? = null

    fun reset() {
        objects.clear()
        afterCopy = null
    }

    override fun presignUpload(
        objectKey: String,
        contentType: String,
        sizeBytes: Long,
    ) = PresignedUpload("http://fake/$objectKey", "PUT", mapOf("Content-Type" to contentType), Instant.now().plusSeconds(300))

    override fun inspect(objectKey: String): StoredObject? {
        val bytes = objects[objectKey] ?: return null
        return StoredObject(bytes.size.toLong(), bytes.copyOf(minOf(12, bytes.size)), bytes.contentHashCode().toString())
    }

    override fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean {
        val bytes = objects[from] ?: return false
        objects[to] = bytes
        afterCopy?.invoke()
        return true
    }

    override fun deleteQuietly(objectKeys: Collection<String>) {
        objectKeys.forEach { objects.remove(it) }
    }
}

@TestConfiguration
class FakeRecordingStorageConfig {
    @Bean
    @Primary
    fun fakeRecordingStorage(): FakeRecordingStorage = FakeRecordingStorage()
}
