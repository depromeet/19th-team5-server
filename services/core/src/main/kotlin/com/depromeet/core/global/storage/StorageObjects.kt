package com.depromeet.core.global.storage

import java.time.Instant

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

/** @property head 파일 앞부분. 파일이 더 짧으면 있는 만큼만 */
class StoredObject(
    val sizeBytes: Long,
    val head: ByteArray,
    /** 읽은 시점의 객체 버전. 복사할 때 같은 버전인지 확인하는 데 쓴다 */
    val etag: String,
)
