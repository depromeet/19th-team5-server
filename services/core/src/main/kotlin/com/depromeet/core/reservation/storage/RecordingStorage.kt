package com.depromeet.core.reservation.storage

import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.global.storage.StoredObject

/** 답변 녹음이 있는 저장소 (ADR-0071). 모든 호출은 DB 트랜잭션과 잠금 밖에서 한다 */
interface RecordingStorage {
    /** 선언한 크기와 [contentType]이 서명에 들어 있어 다른 요청은 저장소가 거절한다 */
    fun presignUpload(
        objectKey: String,
        contentType: String,
        sizeBytes: Long,
    ): PresignedUpload

    /** 객체 크기와 앞 12바이트. 객체가 없거나 읽는 도중 바뀌면 null */
    fun inspect(objectKey: String): StoredObject?

    fun copyIfUnchanged(
        from: String,
        to: String,
        etag: String,
    ): Boolean

    fun deleteQuietly(objectKeys: Collection<String>)
}
