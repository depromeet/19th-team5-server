package com.depromeet.core.resume.domain

/**
 * 자기소개서 입력 규칙 (docs/design/resume.md `cover_letter`). 본문은 2,000자까지다 (정책 DOC-03).
 * 개수 제한은 없다.
 */
object CoverLetterPolicy {
    const val CONTENT_MAX = 2000

    fun isValidContent(raw: String): Boolean = ResumeText.isValid(raw, CONTENT_MAX, allowNewline = true)
}
