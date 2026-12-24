package com.depromeet.core.global.web

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import java.time.DateTimeException
import java.time.Instant
import java.util.Base64

/** 최신순 목록에서 앞쪽의 마지막 행. 다음 쪽은 `(시각, ID)`가 이보다 작은 행이다 */
data class PageToken(
    val at: Instant,
    val id: Long,
) {
    /** 클라이언트가 해석하지 않는 값이라는 뜻으로 감싼다 */
    fun encode(): String = Base64.getUrlEncoder().withoutPadding().encodeToString("$at $id".toByteArray())

    companion object {
        /** 어떤 행보다 뒤인 값. 첫 쪽도 같은 쿼리로 읽는다 */
        private val FIRST = PageToken(Instant.parse("9999-12-31T00:00:00Z"), Long.MAX_VALUE)

        fun decode(raw: String?): PageToken {
            if (raw == null) return FIRST
            try {
                val (at, id) = String(Base64.getUrlDecoder().decode(raw)).split(" ", limit = 2)
                return PageToken(Instant.parse(at), id.toLong())
            } catch (_: IllegalArgumentException) {
                throw BusinessException(ErrorCode.INVALID_REQUEST)
            } catch (_: IndexOutOfBoundsException) {
                throw BusinessException(ErrorCode.INVALID_REQUEST)
            } catch (_: DateTimeException) {
                throw BusinessException(ErrorCode.INVALID_REQUEST)
            }
        }
    }
}

/** 목록 한 쪽. [nextPageToken]이 null이면 마지막이다 */
data class Page<T>(
    val items: List<T>,
    val nextPageToken: String?,
) {
    fun <R> map(transform: (T) -> R): Page<R> = Page(items.map(transform), nextPageToken)

    companion object {
        const val SIZE = 50

        /** 다음 쪽이 있는지 알려고 한 행 더 읽는다 */
        const val FETCH_SIZE = SIZE + 1

        /** [FETCH_SIZE]까지 읽은 행을 한 쪽으로 자른다 */
        fun <T> of(
            rows: List<T>,
            tokenOf: (T) -> PageToken,
        ): Page<T> {
            val items = rows.take(SIZE)
            return Page(items, if (rows.size > SIZE) tokenOf(items.last()).encode() else null)
        }
    }
}
