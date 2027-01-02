package com.depromeet.core.resume.storage

import com.depromeet.core.global.storage.S3Config
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.core.env.SystemEnvironmentPropertySource
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import java.net.URI
import java.time.Duration

/** S3 클라이언트는 내부 주소, presigner는 공개 주소를 쓴다 (ADR-0044). 운영은 endpoint를 비워 실제 S3를 쓴다 */
class S3ConfigTest {
    private val runner =
        ApplicationContextRunner()
            .withUserConfiguration(S3Config::class.java)
            .withPropertyValues(
                "portfolio.storage.bucket=portfolio",
                "portfolio.storage.access-key=test",
                "portfolio.storage.secret-key=testtesttest",
            )

    private fun presignedUri(presigner: S3Presigner): URI =
        presigner
            .presignGetObject(
                GetObjectPresignRequest
                    .builder()
                    .signatureDuration(Duration.ofMinutes(5))
                    .getObjectRequest { it.bucket("portfolio").key("portfolios/7/a.pdf") }
                    .build(),
            ).url()
            .toURI()

    @Test
    fun `공개 주소가 있으면 URL은 공개 주소로 서명하고 클라이언트는 내부 주소를 쓴다`() {
        runner
            .withPropertyValues(
                "portfolio.storage.region=us-east-1",
                "portfolio.storage.path-style=true",
                "portfolio.storage.endpoint=http://seaweedfs:8333",
                "portfolio.storage.public-endpoint=http://localhost:8333",
            ).run { context ->
                val url = presignedUri(context.getBean(S3Presigner::class.java))
                assertThat(url.host).isEqualTo("localhost")
                assertThat(url.port).isEqualTo(8333)
                assertThat(url.path).isEqualTo("/portfolio/portfolios/7/a.pdf")
                assertThat(context.getBean(S3Client::class.java).serviceClientConfiguration().endpointOverride())
                    .contains(URI.create("http://seaweedfs:8333"))
            }
    }

    @Test
    fun `공개 주소가 없으면 내부 주소로 서명한다`() {
        runner
            .withPropertyValues(
                "portfolio.storage.region=us-east-1",
                "portfolio.storage.path-style=true",
                "portfolio.storage.endpoint=http://localhost:8333",
            ).run { context ->
                assertThat(presignedUri(context.getBean(S3Presigner::class.java)).host).isEqualTo("localhost")
            }
    }

    @Test
    fun `endpoint를 비우면 실제 S3 주소로 서명한다`() {
        runner.run { context ->
            val url = presignedUri(context.getBean(S3Presigner::class.java))
            assertThat(url.host).isEqualTo("portfolio.s3.ap-northeast-2.amazonaws.com")
            assertThat(context.getBean(S3Client::class.java).serviceClientConfiguration().endpointOverride()).isEmpty
        }
    }

    @Test
    fun `compose가 넘기는 환경 변수 이름으로 주소가 바인딩된다`() {
        runner
            .withPropertyValues("portfolio.storage.region=us-east-1", "portfolio.storage.path-style=true")
            .withInitializer { context ->
                context.environment.propertySources.addFirst(
                    SystemEnvironmentPropertySource(
                        "systemEnvironment",
                        mapOf(
                            "PORTFOLIO_STORAGE_ENDPOINT" to "http://seaweedfs:8333",
                            "PORTFOLIO_STORAGE_PUBLIC_ENDPOINT" to "http://192.168.0.10:8333",
                        ),
                    ),
                )
            }.run { context ->
                assertThat(presignedUri(context.getBean(S3Presigner::class.java)).host).isEqualTo("192.168.0.10")
                assertThat(context.getBean(S3Client::class.java).serviceClientConfiguration().endpointOverride())
                    .contains(URI.create("http://seaweedfs:8333"))
            }
    }

    @Test
    fun `환경 변수로 빈 문자열이 들어와도 비운 것으로 본다`() {
        runner
            .withPropertyValues(
                "portfolio.storage.endpoint=",
                "portfolio.storage.public-endpoint=",
            ).run { context ->
                assertThat(presignedUri(context.getBean(S3Presigner::class.java)).host)
                    .isEqualTo("portfolio.s3.ap-northeast-2.amazonaws.com")
            }
    }

    @Test
    fun `정책 값은 기본값이 있고 설정으로 바꿀 수 있다`() {
        runner.run { context ->
            val defaults = context.getBean(PortfolioProperties::class.java)
            assertThat(defaults.maxFileBytes).isEqualTo(20L * 1024 * 1024)
            assertThat(defaults.maxCount).isEqualTo(2)
            assertThat(defaults.pendingTtl).isEqualTo(Duration.ofMinutes(15))
        }
        runner.withPropertyValues("portfolio.max-count=3", "portfolio.max-file-bytes=1048576").run { context ->
            val props = context.getBean(PortfolioProperties::class.java)
            assertThat(props.maxCount).isEqualTo(3)
            assertThat(props.maxFileBytes).isEqualTo(1048576L)
        }
    }
}
