package com.depromeet.core.resume.domain

/**
 * 자기소개서 입력 규칙 (docs/design/resume.md `cover_letter`). 길이는 정책이 정하지 않아 개발 임시값이다.
 * 개수 제한은 없다.
 */
object CoverLetterPolicy {
    const val TITLE_MAX = 50
    const val CONTENT_MAX = 1500

    fun isValidTitle(raw: String): Boolean = ResumeText.isValid(raw, TITLE_MAX, allowNewline = false)

    fun isValidContent(raw: String): Boolean = ResumeText.isValid(raw, CONTENT_MAX, allowNewline = true)
}
