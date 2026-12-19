package com.depromeet.core.auth.jwt

import com.nimbusds.jose.jwk.RSAKey
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateCrtKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.RSAPublicKeySpec
import java.util.Base64

/**
 * Secrets Manager 시크릿 문자열을 [SigningKeys]로 바꾼다 (ADR-0010).
 *
 * 형식: `{"signing_kid":"2026-12-key1","keys":[{"kid":"2026-12-key1","pem":"-----BEGIN PRIVATE KEY-----..."}]}`.
 * `pem`은 PKCS#8 개인키다(`openssl genpkey`가 만드는 형식).
 * 잘못된 입력의 오류 메시지에는 kid와 이유만 싣고 시크릿 내용은 싣지 않는다.
 */
class SigningKeySecretParser {
    private val mapper = JsonMapper.builder().build()

    fun parse(secret: String): SigningKeys {
        val root =
            try {
                mapper.readTree(secret)
            } catch (_: Exception) {
                throw IllegalArgumentException("시크릿이 JSON 형식이 아닙니다.")
            }
        val signingKid = root.text("signing_kid") ?: throw IllegalArgumentException("signing_kid가 없습니다.")
        val entries = root.get("keys")
        require(entries != null && entries.isArray) { "keys 목록이 없습니다." }
        val keys =
            (0 until entries.size()).map { entries.get(it) }.map { entry ->
                val kid = entry.text("kid") ?: throw IllegalArgumentException("kid가 없는 키가 있습니다.")
                val pem = entry.text("pem") ?: throw IllegalArgumentException("pem이 없는 키가 있습니다: $kid")
                toRsaKey(kid, pem)
            }
        return SigningKeys(keys, signingKid)
    }

    private fun JsonNode.text(name: String): String? = get(name)?.takeIf { it.isString }?.asString()?.takeIf { it.isNotBlank() }

    private fun toRsaKey(
        kid: String,
        pem: String,
    ): RSAKey {
        require(pem.contains(BEGIN) && pem.contains(END)) { "PKCS#8 형식($BEGIN)이어야 합니다: $kid" }
        val der =
            try {
                Base64.getDecoder().decode(pem.substringAfter(BEGIN).substringBefore(END).filterNot { it.isWhitespace() })
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("pem 본문이 Base64가 아닙니다: $kid")
            }
        val privateKey =
            try {
                KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(der))
            } catch (_: Exception) {
                throw IllegalArgumentException("RSA 개인키(PKCS#8)로 읽을 수 없습니다: $kid")
            }
        require(privateKey is RSAPrivateCrtKey) { "공개키를 만들 수 있는 RSA 개인키가 아닙니다: $kid" }
        val publicKey = KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(privateKey.modulus, privateKey.publicExponent))
        return RSAKey
            .Builder(publicKey as java.security.interfaces.RSAPublicKey)
            .privateKey(privateKey)
            .keyID(kid)
            .build()
    }

    private companion object {
        const val BEGIN = "-----BEGIN PRIVATE KEY-----"
        const val END = "-----END PRIVATE KEY-----"
    }
}
