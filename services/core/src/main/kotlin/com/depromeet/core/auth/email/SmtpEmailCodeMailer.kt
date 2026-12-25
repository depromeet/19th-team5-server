package com.depromeet.core.auth.email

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
        MimeMessageHelper(message, false, Charsets.UTF_8.name()).apply {
            setFrom(from, SENDER_NAME)
            setTo(email)
            setSubject("[$SENDER_NAME] $action 인증번호를 확인해 주세요")
            setText(
                "${action}을 위해 아래 인증번호를 입력해 주세요.\n\n$code\n\n" +
                    "인증번호는 ${codeTtl.toMinutes()}분 동안 유효합니다.\n요청한 적이 없다면 이 메일은 무시해 주세요.",
            )
        }
        sender.send(message)
    }

    /** 시험용 예약 도메인. 보내면 반송만 쌓여 발신 평판이 나빠진다 */
    private fun isReserved(email: String): Boolean {
        val domain = email.substringAfterLast('@')
        return domain == "example.com" || domain.endsWith(".test")
    }

    private companion object {
        const val SENDER_NAME = "MOING"
    }
}
