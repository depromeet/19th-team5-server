package com.depromeet.core.global.storage

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * S3 연결 설정. 포트폴리오와 녹음이 함께 쓴다. [bucket]은 포트폴리오 버킷이다 (ADR-0044, ADR-0045). 운영은 endpoint와 자격 증명을 비워 실제 S3와 IAM 역할을 쓴다.
 * 로컬 값은 application.yml의 local 블록에 있다.
 *
 * @property bucket 버킷 이름
 * @property region 리전. 로컬 에뮬레이터는 아무 값이나 된다
 * @property endpoint core가 S3를 직접 부르는 내부 주소(HeadObject, 삭제 등). 비우면 실제 S3
 * @property publicEndpoint 브라우저가 열 URL을 서명할 때 쓰는 공개 주소. 비우면 [endpoint]와 같다
 * @property pathStyle `host/bucket` 형태로 접근한다. 로컬 에뮬레이터에 필요하다
 * @property accessKey 비우면 기본 자격 증명 체인(IAM 역할)을 쓴다
 * @property secretKey [accessKey]와 함께 둔다
 * @property corsAllowedOrigins local 프로필이 버킷을 만들 때 CORS에 허용할 origin. 운영 버킷의 CORS는 인프라에서 설정한다
 * @property initBucket local 프로필에서 버킷과 CORS를 만든다. 테스트에서는 끈다
 */
@ConfigurationProperties("portfolio.storage")
data class PortfolioStorageProperties(
    val bucket: String = "portfolio",
    val region: String = "ap-northeast-2",
    val endpoint: String? = null,
    val publicEndpoint: String? = null,
    val pathStyle: Boolean = false,
    val accessKey: String? = null,
    val secretKey: String? = null,
    val corsAllowedOrigins: List<String> = emptyList(),
    val initBucket: Boolean = true,
) {
    val internalEndpointOrNull: String? get() = endpoint?.trim()?.takeIf { it.isNotEmpty() }

    /** URL 서명에 쓰는 주소. 공개 주소가 없으면 내부 주소와 같다 */
    val signingEndpointOrNull: String? get() = publicEndpoint?.trim()?.takeIf { it.isNotEmpty() } ?: internalEndpointOrNull

    val hasStaticCredentials: Boolean get() = !accessKey.isNullOrBlank() && !secretKey.isNullOrBlank()
}
