package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.PresignedDownload
import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.global.storage.StoredObject
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 메모리에 객체를 두는 저장소. 서비스 테스트가 S3 없이 시작·완료·삭제 흐름을 본다.
 * 실제 S3와의 동작은 [S3PortfolioStorageTest]와 API 테스트가 본다.
 */
class FakePortfolioStorage : PortfolioStorage {
    val objects = ConcurrentHashMap<String, ByteArray>()
    val deleted = CopyOnWriteArrayList<String>()

    /** 저장소를 부르는 순간에 끼어들어 볼 것이 있을 때. 예: 그때 DB 잠금이 풀려 있는가 */
    @Volatile var onCall: (() -> Unit)? = null

    /** 읽기 링크 발급이 실패해야 하는 객체 키 */
    val failingDownloadKeys: MutableSet<String> = ConcurrentHashMap.newKeySet()

    fun reset() {
        failingDownloadKeys.clear()
        objects.clear()
        deleted.clear()
        onCall = null
        beforeCopy = null
    }

    fun put(
        key: String,
        bytes: ByteArray,
    ) {
        objects[key] = bytes
    }

    override fun presignUpload(
        objectKey: String,
        sizeBytes: Long,
    ): PresignedUpload {
        onCall?.invoke()
        return PresignedUpload(
            "http://fake/upload/$objectKey",
            "PUT",
            mapOf("Content-Type" to "application/pdf"),
            Instant.now().plusSeconds(300),
        )
    }

    override fun presignDownload(
        objectKey: String,
        fileName: String,
        ttl: Duration?,
    ): PresignedDownload {
        onCall?.invoke()
        check(objectKey !in failingDownloadKeys) { "읽기 링크 발급 실패(테스트)" }
        return PresignedDownload("http://fake/download/$objectKey", Instant.now().plus(ttl ?: Duration.ofSeconds(300)))
    }

    override fun inspect(objectKey: String): StoredObject? {
        onCall?.invoke()
        val bytes = objects[objectKey] ?: return null
        return StoredObject(bytes.size.toLong(), bytes.copyOf(minOf(5, bytes.size)), etagOf(bytes))
    }

    /** 복사 직전에 끼어들어 볼 것이 있을 때. 예: 검증과 복사 사이에 같은 URL로 다시 올리는 경우 */
    @Volatile var beforeCopy: (() -> Unit)? = null

    override fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean {
        beforeCopy?.invoke()
        val bytes = objects[from] ?: return false
        if (etagOf(bytes) != etag) return false
        objects[to] = bytes
        return true
    }

    private fun etagOf(bytes: ByteArray): String = bytes.contentHashCode().toString()

    override fun deleteQuietly(objectKeys: Collection<String>) {
        objectKeys.forEach {
            objects.remove(it)
            deleted += it
        }
    }
}

/** `@Import`하면 실제 S3 구현 대신 [FakePortfolioStorage]를 쓴다 */
@TestConfiguration
class FakePortfolioStorageConfig {
    @Bean
    @Primary
    fun fakePortfolioStorage(): FakePortfolioStorage = FakePortfolioStorage()
}
