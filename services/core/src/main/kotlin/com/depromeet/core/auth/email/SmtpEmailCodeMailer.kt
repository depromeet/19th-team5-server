package com.depromeet.core.auth.email

import org.springframework.core.io.ClassPathResource
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import java.time.Duration

/** 인증코드 메일을 SMTP로 보낸다 (ADR-0062). 실패는 호출한 [EmailCodeMailDispatcher]가 받는다 */
class SmtpEmailCodeMailer(
    private val sender: JavaMailSender,
    private val from: String,
    private val codeTtl: Duration,
) : EmailCodeMailer {
    override fun send(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    ) {
        if (isReserved(email)) return
        val action =
            when (purpose) {
                EmailVerificationPurpose.SIGNUP -> "회원가입"
                EmailVerificationPurpose.PASSWORD_RESET -> "비밀번호 재설정"
            }
        val message = sender.createMimeMessage()
        MimeMessageHelper(message, true, Charsets.UTF_8.name()).apply {
            setFrom(from, SENDER_NAME)
            setTo(email)
            setSubject("[$SENDER_NAME] $action 인증번호를 확인해 주세요")
            // HTML을 못 읽는 메일 앱은 텍스트 본문을 보여 준다
            val minutes = codeTtl.toMinutes()
            setText(
                "${action}을 위해 아래 인증번호를 입력해 주세요.\n\n$code\n\n" +
                    "인증번호는 ${minutes}분 동안 유효합니다.\n요청한 적이 없다면 이 메일은 무시해 주세요.",
                html(action, code, minutes),
            )
        }
        sender.send(message)
    }

    private fun html(
        action: String,
        code: String,
        minutes: Long,
    ): String =
        template
            .replace("{{sender}}", SENDER_NAME)
            .replace("{{action}}", action)
            .replace("{{code}}", code)
            .replace("{{minutes}}", minutes.toString())

    /**
     * 디자인은 `resources/templates/email-code.html`에서 고친다. 파일이 없으면 기동할 때 실패한다.
     * 메일 앱은 스타일시트와 flex를 지원하지 않는 곳이 많아 표와 인라인 스타일만 쓴다. 이미지는 차단될 수 있어 넣지 않는다.
     * `{{...}}` 자리에는 서버가 만든 값만 넣으므로 이스케이프하지 않는다. 템플릿의 주석은 받는 사람에게도 전달된다.
     */
    private val template = ClassPathResource("templates/email-code.html").getContentAsString(Charsets.UTF_8)

    /** 시험용 예약 도메인. 보내면 반송만 쌓여 발신 평판이 나빠진다 */
    private fun isReserved(email: String): Boolean {
        val domain = email.substringAfterLast('@')
        return domain == "example.com" || domain.endsWith(".test")
    }

    private companion object {
        const val SENDER_NAME = "MOING"
    }
}
