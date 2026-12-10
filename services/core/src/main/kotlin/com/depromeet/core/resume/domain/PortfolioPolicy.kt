package com.depromeet.core.resume.domain

import com.depromeet.core.global.text.VisibleText
import java.util.UUID

/**
 * 포트폴리오 입력 규칙 (docs/design/resume.md 「포트폴리오」). 크기·개수 상한은 정책이 정하므로 호출하는 쪽이 설정값을 넘긴다.
 * 파일 이름은 화면에 보이는 값이라 고치지 않고 검사만 한다. 이모지는 파일 이름에 흔하므로 막지 않는다.
 */
object PortfolioPolicy {
    const val FILE_NAME_MAX = 255
    private const val EXTENSION = ".pdf"

    /** 확장자와 무관하게 이름으로 쓸 수 있는 값인가. 공백만 있거나 제어 문자가 있거나 너무 길면 아니다. 제어 문자는 읽기 URL의 `Content-Disposition`을 깨뜨릴 수 있다 */
    fun isPlainFileName(raw: String): Boolean =
        raw.isNotBlank() &&
            !VisibleText.hasControlChar(raw, false) &&
            raw.codePointCount(0, raw.length) <= FILE_NAME_MAX

    fun isValidFileName(raw: String): Boolean = isPlainFileName(raw) && isPdfName(raw)

    /** 확장자만 본다. 내용은 완료 때 파일 앞 5바이트로 확인한다 */
    fun isPdfName(raw: String): Boolean = raw.length > EXTENSION.length && raw.endsWith(EXTENSION, ignoreCase = true)

    fun isValidSize(
        sizeBytes: Long,
        maxFileBytes: Long,
    ): Boolean = sizeBytes in 1..maxFileBytes

    /** 객체 키에는 회원 ID와 UUID만 쓴다. 파일 이름을 넣지 않는다 */
    fun objectKey(
        memberId: Long,
        id: UUID = UUID.randomUUID(),
    ): String = "portfolios/$memberId/$id.pdf"
}
