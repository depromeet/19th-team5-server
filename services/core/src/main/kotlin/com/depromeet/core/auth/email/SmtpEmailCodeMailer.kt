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

    /**
     * 메일 앱은 스타일시트와 flex를 지원하지 않는 곳이 많아 표와 인라인 스타일만 쓴다. 이미지는 차단될 수 있어 넣지 않는다.
     * 넣는 값은 서버가 만든 것뿐이라 이스케이프하지 않는다.
     */
    private fun html(
        action: String,
        code: String,
        minutes: Long,
    ): String =
        """
        <!DOCTYPE html>
        <html lang="ko">
        <head><meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1"></head>
        <body style="margin:0;padding:24px 12px;background:#FFFFFF;font-family:Pretendard,'Apple SD Gothic Neo','Malgun Gothic',sans-serif;color:#192839;">
        <table role="presentation" width="100%" cellpadding="0" cellspacing="0" style="max-width:480px;margin:0 auto;border:1px solid #E0E5F4;border-radius:12px;border-collapse:separate;overflow:hidden;">
        <tr><td style="background:#6A56E6;color:#FFFFFF;padding:20px 28px;font-size:18px;font-weight:bold;letter-spacing:1px;">$SENDER_NAME</td></tr>
        <tr><td style="padding:32px 28px;">
        <div style="font-size:22px;font-weight:bold;line-height:1.4;">$action 인증번호예요</div>
        <div style="font-size:14px;color:#5E6982;margin-top:8px;">아래 6자리 숫자를 화면에 입력해 주세요.</div>
        <div style="background:#F2EFFE;border-radius:8px;text-align:center;padding:24px 0;margin:24px 0;font-size:32px;font-weight:bold;letter-spacing:8px;color:#4434A8;">$code</div>
        <div style="font-size:13px;color:#5E6982;line-height:1.8;">· 인증번호는 ${minutes}분 동안 유효해요.<br>· 요청한 적이 없다면 이 메일은 무시해 주세요.</div>
        </td></tr>
        <tr><td style="background:#F4F7FB;border-top:1px solid #E0E5F4;padding:16px 28px;font-size:12px;color:#5E6982;line-height:1.6;">발신 전용 메일이라 답장할 수 없어요.<br>모잉, 음성으로 연습하는 모의면접</td></tr>
        </table>
        </body>
        </html>
        """.trimIndent()

    /** 시험용 예약 도메인. 보내면 반송만 쌓여 발신 평판이 나빠진다 */
    private fun isReserved(email: String): Boolean {
        val domain = email.substringAfterLast('@')
        return domain == "example.com" || domain.endsWith(".test")
    }

    private companion object {
        const val SENDER_NAME = "MOING"
    }
}
