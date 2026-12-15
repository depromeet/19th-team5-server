package com.depromeet.core.auth.jwt

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.RSASSASigner
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.RSAKey
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.Base64

class SigningKeySecretParserTest {
    private val parser = SigningKeySecretParser()

    @Test
    fun `시크릿의 PEM 개인키를 읽어 서명에 쓸 수 있는 키로 만든다`() {
        val original = TestKeys.rsa("2026-12-key1")

        val keys = parser.parse(secretJson("2026-12-key1", original))

        assertThat(keys.signing.keyID).isEqualTo("2026-12-key1")
        assertThat(keys.signing.modulus).isEqualTo(original.modulus)
        assertThat(keys.signing.isPrivate).isTrue()
        // 읽은 개인키로 서명하고 공개키로 검증된다 (키 쌍이 맞는지)
        val jws = JWSObject(JWSHeader.Builder(JWSAlgorithm.RS256).keyID("2026-12-key1").build(), Payload("hello"))
        jws.sign(RSASSASigner(keys.signing))
        assertThat(jws.verify(RSASSAVerifier(keys.signing.toRSAPublicKey()))).isTrue()
    }

    @Test
    fun `키가 둘이면 signing_kid로 서명 키를 고르고 둘 다 검증용 목록에 둔다`() {
        val old = TestKeys.rsa("2026-06-key1")
        val new = TestKeys.rsa("2026-12-key1")

        val keys = parser.parse(secretJson("2026-12-key1", old, new))

        assertThat(keys.signing.keyID).isEqualTo("2026-12-key1")
        assertThat(keys.publicJwkSet().keys.map { it.keyID }).containsExactly("2026-06-key1", "2026-12-key1")
    }

    @Test
    fun `공개 JWKS에는 개인키 값이 없다`() {
        val keys = parser.parse(secretJson("2026-12-key1", TestKeys.rsa("2026-12-key1")))

        assertThat(keys.publicJwkSet().toString()).doesNotContain("\"d\"", "\"p\"", "\"q\"", "\"dp\"", "\"dq\"", "\"qi\"")
    }

    @Test
    fun `JSON이 아니면 거부하고 내용을 메시지에 싣지 않는다`() {
        assertThatThrownBy { parser.parse("not-json-SECRET-LOOKING-VALUE") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .satisfies({ error -> assertThat(error.message).doesNotContain("SECRET-LOOKING-VALUE") })
    }

    @Test
    fun `signing_kid가 없으면 거부한다`() {
        val json = """{"keys":[{"kid":"k1","pem":"x"}]}"""

        assertThatThrownBy { parser.parse(json) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("signing_kid")
    }

    @Test
    fun `keys 목록이 없으면 거부한다`() {
        assertThatThrownBy { parser.parse("""{"signing_kid":"k1"}""") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("keys")
    }

    @Test
    fun `keys 목록이 비어 있으면 거부한다`() {
        assertThatThrownBy { parser.parse("""{"signing_kid":"k1","keys":[]}""") }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `항목에 kid나 pem이 없으면 거부한다`() {
        assertThatThrownBy { parser.parse("""{"signing_kid":"k1","keys":[{"kid":"k1"}]}""") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("pem")
        assertThatThrownBy { parser.parse("""{"signing_kid":"k1","keys":[{"pem":"x"}]}""") }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("kid")
    }

    @Test
    fun `PKCS#8이 아닌 PEM은 거부한다`() {
        val pkcs1 = "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----"
        val json = """{"signing_kid":"k1","keys":[{"kid":"k1","pem":${quote(pkcs1)}}]}"""

        assertThatThrownBy { parser.parse(json) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("PKCS#8")
            .hasMessageContaining("k1")
    }

    @Test
    fun `깨진 PEM은 거부하고 본문을 메시지에 싣지 않는다`() {
        val broken = "-----BEGIN PRIVATE KEY-----\nQUJDREVGR0hJSktMTU5PUA==\n-----END PRIVATE KEY-----"
        val json = """{"signing_kid":"k1","keys":[{"kid":"k1","pem":${quote(broken)}}]}"""

        assertThatThrownBy { parser.parse(json) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("k1")
            .satisfies({ error -> assertThat(error.message).doesNotContain("QUJDREVGR0hJSktMTU5PUA") })
    }

    @Test
    fun `Base64가 아닌 PEM 본문은 거부한다`() {
        val broken = "-----BEGIN PRIVATE KEY-----\n!!!not base64!!!\n-----END PRIVATE KEY-----"
        val json = """{"signing_kid":"k1","keys":[{"kid":"k1","pem":${quote(broken)}}]}"""

        assertThatThrownBy { parser.parse(json) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("k1")
    }

    @Test
    fun `2048비트보다 짧은 키는 거부한다`() {
        assertThatThrownBy { parser.parse(secretJson("weak", TestKeys.rsa("weak", bits = 1024))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("2048")
    }

    @Test
    fun `kid가 겹치면 거부한다`() {
        val a = TestKeys.rsa("k1")
        val b = TestKeys.rsa("k1")

        assertThatThrownBy { parser.parse(secretJson("k1", a, b)) }
            .isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `목록에 없는 signing_kid는 거부한다`() {
        assertThatThrownBy { parser.parse(secretJson("k2", TestKeys.rsa("k1"))) }
            .isInstanceOf(IllegalArgumentException::class.java)
            .hasMessageContaining("k2")
    }

    private fun secretJson(
        signingKid: String,
        vararg keys: RSAKey,
    ): String {
        val entries = keys.joinToString(",") { """{"kid":"${it.keyID}","pem":${quote(pem(it))}}""" }
        return """{"signing_kid":"$signingKid","keys":[$entries]}"""
    }

    /** PKCS#8 PEM. `openssl genpkey`가 만드는 것과 같은 형식 */
    private fun pem(key: RSAKey): String {
        val body = Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(key.toRSAPrivateKey().encoded)
        return "-----BEGIN PRIVATE KEY-----\n$body\n-----END PRIVATE KEY-----"
    }

    private fun quote(text: String): String = "\"" + text.replace("\n", "\\n") + "\""
}
