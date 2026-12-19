package com.depromeet.core.resume.storage

import java.time.Duration
import java.time.Instant

/**
 * 포트폴리오 PDF가 있는 저장소 (ADR-0044). 서비스는 S3를 모르고 이 인터페이스만 쓴다.
 * 모든 호출은 DB 트랜잭션과 잠금 밖에서 한다.
 */
interface PortfolioStorage {
    /** 브라우저가 파일을 바로 올릴 URL. 선언한 크기와 `application/pdf`가 서명에 들어 있어 다른 요청은 저장소가 거절한다 */
    fun presignUpload(
        objectKey: String,
        sizeBytes: Long,
    ): PresignedUpload

    /** 브라우저가 파일을 열 URL. [fileName]은 내려받을 때 보이는 이름이다 */
    fun presignDownload(
        objectKey: String,
        fileName: String,
        ttl: Duration? = null,
    ): PresignedDownload

    /** 객체 크기와 앞 5바이트를 읽는다. 객체가 없거나, 읽는 도중 바뀌거나 지워지면 null */
    fun inspect(objectKey: String): StoredObject?

    /**
     * 검증한 객체를 [to]로 복사한다. [from]이 [StoredObject.etag]와 다르게 바뀌었거나 그 사이 지워졌으면 복사하지 않고 false다.
     * [to]는 클라이언트가 쓸 수 있는 URL이 없는 키여야 한다. [from]은 지우지 않는다.
     */
    fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean

    /** 객체를 지운다. 없어도 성공이다. 실패하면(키별 실패 포함) 로그만 남기고 던지지 않는다(고아 객체는 DB 정합성보다 덜 해롭다) */
    fun deleteQuietly(objectKeys: Collection<String>)
}

/** @property headers 업로드 요청에 그대로 실어야 하는 헤더. 크기(`Content-Length`)는 브라우저가 파일 크기로 채운다 */
data class PresignedUpload(
    val url: String,
    val method: String,
    val headers: Map<String, String>,
    val expiresAt: Instant,
)

data class PresignedDownload(
    val url: String,
    val expiresAt: Instant,
)

/** @property head 파일 앞 최대 5바이트. 크기가 5바이트 미만이면 있는 만큼만 */
class StoredObject(
    val sizeBytes: Long,
    val head: ByteArray,
    /** 읽은 시점의 객체 버전. 복사할 때 같은 버전인지 확인하는 데 쓴다 */
    val etag: String,
) {
    /** PDF 파일의 첫 5바이트(`%PDF-`)다. 내용 검사는 이것뿐이다 */
    val looksLikePdf: Boolean get() = head.size >= PDF_MAGIC.size && head.copyOf(PDF_MAGIC.size).contentEquals(PDF_MAGIC)

    companion object {
        val PDF_MAGIC = "%PDF-".toByteArray(Charsets.US_ASCII)
    }
}
