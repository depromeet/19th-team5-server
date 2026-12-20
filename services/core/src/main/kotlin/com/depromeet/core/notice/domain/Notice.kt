package com.depromeet.core.notice.domain

import com.depromeet.core.global.text.VisibleText
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** 운영자가 등록하는 로비 공지 한 건 (docs/design/lobby.md 「공지」, 정책 LOB-09). 입력 규칙은 [NoticePolicy]가 확인한 뒤에 만든다 */
@Entity
@Table(name = "notice")
class Notice(
    title: String,
    content: String,
    pinned: Boolean,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false)
    var title: String = title
        protected set

    @Column(nullable = false)
    var content: String = content
        protected set

    @Column(nullable = false)
    var pinned: Boolean = pinned
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    /** 넘긴 값만 바꾼다. `createdAt`은 바뀌지 않으므로 목록 순서도 그대로다 */
    fun change(
        title: String?,
        content: String?,
        pinned: Boolean?,
        now: Instant,
    ) {
        title?.let { this.title = it }
        content?.let { this.content = it }
        pinned?.let { this.pinned = it }
        updatedAt = now
    }
}

/** 공지 입력 규칙. 정책에 길이 제한이 없어 개발에서 정한 임시값이다 */
object NoticePolicy {
    const val TITLE_MAX = 50
    const val CONTENT_MAX = 2000

    /** 보이는 글자 1~50, 한 줄, 공백만 불가 */
    fun isValidTitle(raw: String): Boolean =
        raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline = false) && VisibleText.fits(raw, TITLE_MAX)

    /** 보이는 글자 1~2,000, 줄바꿈 허용, 공백만 불가 */
    fun isValidContent(raw: String): Boolean =
        raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline = true) && VisibleText.fits(raw, CONTENT_MAX)
}
