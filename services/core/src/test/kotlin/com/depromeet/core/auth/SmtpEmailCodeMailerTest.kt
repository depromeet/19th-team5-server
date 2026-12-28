package com.depromeet.core.auth

import com.depromeet.core.auth.email.EmailVerificationPurpose
import com.depromeet.core.auth.email.SmtpEmailCodeMailer
import jakarta.mail.Multipart
import jakarta.mail.Part
import jakarta.mail.internet.InternetAddress
import jakarta.mail.internet.MimeMessage
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.mail.javamail.JavaMailSenderImpl
import java.time.Duration

class SmtpEmailCodeMailerTest {
    private class RecordingSender : JavaMailSenderImpl() {
        val sent = mutableListOf<MimeMessage>()

        override fun doSend(
            mimeMessages: Array<out MimeMessage>,
            originalMessages: Array<out Any>?,
        ) {
            sent += mimeMessages
        }
    }

    private val sender = RecordingSender()
    private val mailer = SmtpEmailCodeMailer(sender, "no-reply@moing.example", Duration.ofMinutes(5))

    @Test
    fun `가입 메일은 MOING 이름으로 제목과 코드가 든 본문을 보낸다`() {
        mailer.send("user@naver.com", EmailVerificationPurpose.SIGNUP, "482913")

        val message = sender.sent.single()
        val from = message.from.single() as InternetAddress
        assertThat(from.address).isEqualTo("no-reply@moing.example")
        assertThat(from.personal).isEqualTo("MOING")
        assertThat(message.allRecipients.map { it.toString() }).containsExactly("user@naver.com")
        assertThat(message.subject).isEqualTo("[MOING] 회원가입 인증번호를 확인해 주세요")
        assertThat(message.body("text/plain")).isEqualTo(
            "회원가입을 위해 아래 인증번호를 입력해 주세요.\n\n482913\n\n인증번호는 5분 동안 유효합니다.\n요청한 적이 없다면 이 메일은 무시해 주세요.",
        )
    }

    @Test
    fun `재설정 메일은 제목과 첫 문장이 비밀번호 재설정이다`() {
        mailer.send("user@naver.com", EmailVerificationPurpose.PASSWORD_RESET, "482913")

        val message = sender.sent.single()
        assertThat(message.subject).isEqualTo("[MOING] 비밀번호 재설정 인증번호를 확인해 주세요")
        assertThat(message.body("text/plain")).startsWith("비밀번호 재설정을 위해")
        assertThat(message.body("text/html")).contains("비밀번호 재설정 인증번호예요").doesNotContain("회원가입")
    }

    @Test
    fun `HTML 본문에 코드와 유효 시간을 담는다`() {
        mailer.send("user@naver.com", EmailVerificationPurpose.SIGNUP, "482913")

        assertThat(sender.sent.single().body("text/html"))
            .contains("회원가입 인증번호예요", ">482913</", "5분 동안 유효해요", "#6A56E6")
            .doesNotContain("{{")
    }

    @Test
    fun `시험용 도메인에는 보내지 않는다`() {
        mailer.send("admin1@moing.test", EmailVerificationPurpose.PASSWORD_RESET, "482913")
        mailer.send("e2e-1@example.com", EmailVerificationPurpose.SIGNUP, "482913")

        assertThat(sender.sent).isEmpty()
    }

    private fun MimeMessage.body(mimeType: String): String {
        saveChanges()
        return checkNotNull(find(this, mimeType)) { "$mimeType 본문이 없다" }
    }

    private fun find(
        part: Part,
        mimeType: String,
    ): String? {
        if (part.isMimeType(mimeType)) return part.content as String
        val multipart = part.content as? Multipart ?: return null
        return (0 until multipart.count).firstNotNullOfOrNull { find(multipart.getBodyPart(it), mimeType) }
    }
}
