package com.depromeet.core.global.web

import jakarta.servlet.http.HttpServletRequest
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.stereotype.Component
import java.net.InetAddress
import java.security.MessageDigest

/**
 * @property originSecret FE 프록시(Vercel)가 [ClientIpResolver.ORIGIN_SECRET_HEADER]에 실어 보내는 값 (AUTH_ORIGIN_SECRET).
 * 비어 있으면 `x-real-ip`를 믿지 않는다
 */
@ConfigurationProperties("auth.client-ip")
data class ClientIpProperties(
    val originSecret: String = "",
)

/**
 * 요청 제한에 쓸 호출자 키를 정한다 (ADR-0066). 공용 서버의 경로는 Vercel → Caddy → core다.
 *
 * 1. 비밀 헤더가 맞으면 Vercel을 거친 요청이므로 Vercel이 넣은 `x-real-ip`를 쓴다
 * 2. 아니면 Caddy에 연결한 주소를 쓴다. Caddy는 들어온 `X-Forwarded-For`를 버리고 연결한 상대를 넣는다.
 *    core에 직접 연결한 상대가 사설 주소일 때만 이 헤더를 믿는다
 * 3. 그 밖에는 연결한 상대의 주소를 쓴다
 *
 * IPv6는 한 사용자가 주소를 많이 가질 수 있어 /64 단위로 묶는다.
 */
@Component
@EnableConfigurationProperties(ClientIpProperties::class)
class ClientIpResolver(
    private val properties: ClientIpProperties,
) {
    fun resolve(request: HttpServletRequest): String {
        val peer = parse(request.remoteAddr)
        val address =
            vercelClient(request)
                ?: peer?.takeIf { isInternal(it) }?.let { parse(request.getHeader(FORWARDED_FOR)?.substringAfterLast(',')) }
                ?: peer
        return address?.let(::keyOf) ?: request.remoteAddr
    }

    private fun vercelClient(request: HttpServletRequest): InetAddress? {
        if (properties.originSecret.isBlank()) return null
        val given = request.getHeader(ORIGIN_SECRET_HEADER) ?: return null
        val matches = MessageDigest.isEqual(given.toByteArray(), properties.originSecret.toByteArray())
        return if (matches) parse(request.getHeader(REAL_IP)) else null
    }

    /** IP 주소 글자만 받는다. 이름을 넘기면 DNS를 조회하므로 모양을 먼저 확인한다 */
    private fun parse(value: String?): InetAddress? {
        val text = value?.trim() ?: return null
        if (!IPV4.matches(text) && !IPV6.matches(text)) return null
        return runCatching { InetAddress.getByName(text) }.getOrNull()
    }

    private fun isInternal(address: InetAddress) = address.isLoopbackAddress || address.isSiteLocalAddress

    private fun keyOf(address: InetAddress): String {
        val bytes = address.address
        if (bytes.size == IPV4_BYTES) return address.hostAddress
        return InetAddress.getByAddress(bytes.copyOf(IPV6_PREFIX_BYTES).copyOf(bytes.size)).hostAddress + "/64"
    }

    companion object {
        const val ORIGIN_SECRET_HEADER = "X-Origin-Secret"
        private const val REAL_IP = "x-real-ip"
        private const val FORWARDED_FOR = "X-Forwarded-For"
        private const val IPV4_BYTES = 4
        private const val IPV6_PREFIX_BYTES = 8
        private val IPV4 = Regex("((25[0-5]|2[0-4]\\d|1?\\d?\\d)\\.){3}(25[0-5]|2[0-4]\\d|1?\\d?\\d)")

        // ':'가 들어 있는 글자는 getByName이 IPv6 주소로만 해석하고 DNS를 조회하지 않는다
        private val IPV6 = Regex("[0-9a-fA-F.]*:[0-9a-fA-F:.]*")
    }
}
