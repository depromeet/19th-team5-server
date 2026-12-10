package com.depromeet.core.resume.storage

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.CORSConfiguration
import software.amazon.awssdk.services.s3.model.CORSRule
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.HeadObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.presigner.S3Presigner
import software.amazon.awssdk.services.s3.presigner.model.GetObjectPresignRequest
import software.amazon.awssdk.services.s3.presigner.model.PutObjectPresignRequest
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * ADR-0043·0044가 기대는 가정을 Java SDK v2와 SeaweedFS 컨테이너로 확인한다.
 * presigned PUT이 서명에 넣은 크기·Content-Type을 S3가 강제하는지, SDK 기본 체크섬 설정이 서명 검증을 깨지 않는지 본다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3PresignCompatTest {
    private val container = SeaweedFsContainer()

    private val http = HttpClient.newHttpClient()
    private val bucket = "portfolio-compat"
    private lateinit var internalEndpoint: String
    private lateinit var publicEndpoint: String
    private lateinit var s3: S3Client

    private fun credentials() = StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "testtesttest"))

    private fun presigner(endpoint: String) =
        S3Presigner
            .builder()
            .endpointOverride(URI.create(endpoint))
            .region(Region.US_EAST_1)
            .credentialsProvider(credentials())
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .build()

    @BeforeAll
    fun start() {
        container.start()
        val port = container.s3Port
        internalEndpoint = "http://localhost:$port"
        // 브라우저가 쓰는 공개 주소 역할. 서버가 S3를 부르는 내부 주소와 호스트 이름을 다르게 둔다
        publicEndpoint = "http://127.0.0.1:$port"
        s3 =
            S3Client
                .builder()
                .endpointOverride(URI.create(internalEndpoint))
                .region(Region.US_EAST_1)
                .credentialsProvider(credentials())
                .forcePathStyle(true)
                .build()
        // 컨테이너가 S3 요청을 받을 때까지 기다린다
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            try {
                s3.listBuckets()
                break
            } catch (e: Exception) {
                check(System.currentTimeMillis() < deadline) { "SeaweedFS가 60초 안에 준비되지 않았다: $e" }
                Thread.sleep(500)
            }
        }
        s3.createBucket { it.bucket(bucket) }
    }

    @AfterAll
    fun stop() {
        s3.close()
        container.stop()
    }

    private fun pdf(size: Int) = "%PDF-".toByteArray() + ByteArray(size - 5) { (it % 251).toByte() }

    private fun putUrl(
        key: String,
        size: Long,
    ): String =
        presigner(publicEndpoint).use {
            it
                .presignPutObject(
                    PutObjectPresignRequest
                        .builder()
                        .signatureDuration(Duration.ofMinutes(5))
                        .putObjectRequest(
                            PutObjectRequest
                                .builder()
                                .bucket(bucket)
                                .key(key)
                                .contentType("application/pdf")
                                .contentLength(size)
                                .build(),
                        ).build(),
                ).url()
                .toString()
        }

    private fun put(
        url: String,
        body: ByteArray,
        contentType: String = "application/pdf",
    ): Int =
        http
            .send(
                HttpRequest
                    .newBuilder(URI.create(url))
                    .header("Content-Type", contentType)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            ).statusCode()

    @Test
    fun `서명한 크기와 Content-Type으로 올리면 성공하고 다르면 거절한다`() {
        val url = putUrl("portfolios/7/size.pdf", 1024)
        println("presigned PUT 쿼리: ${URI.create(url).rawQuery.split("&").joinToString("\n  ") { it.substringBefore("=") }}")

        assertThat(put(url, pdf(1025))).describedAs("선언보다 1바이트 큼").isEqualTo(403)
        assertThat(put(url, pdf(1023))).describedAs("선언보다 1바이트 작음").isEqualTo(403)
        assertThat(put(url, pdf(1024), "text/plain")).describedAs("서명에 없는 Content-Type").isEqualTo(403)
        assertThat(put(url.dropLast(4) + "0000", pdf(1024))).describedAs("서명 변조").isEqualTo(403)
        assertThat(put(url, pdf(1024))).describedAs("정확히 일치").isEqualTo(200)
    }

    @Test
    fun `올린 객체의 크기와 앞 5바이트를 서버가 읽을 수 있다`() {
        val size = 20 * 1024 * 1024
        assertThat(put(putUrl("portfolios/7/head.pdf", size.toLong()), pdf(size))).isEqualTo(200)

        val head =
            s3.headObject(
                HeadObjectRequest
                    .builder()
                    .bucket(bucket)
                    .key("portfolios/7/head.pdf")
                    .build(),
            )
        assertThat(head.contentLength()).isEqualTo(size.toLong())
        val first5 =
            s3
                .getObjectAsBytes(
                    GetObjectRequest
                        .builder()
                        .bucket(bucket)
                        .key("portfolios/7/head.pdf")
                        .range("bytes=0-4")
                        .build(),
                ).asUtf8String()
        assertThat(first5).isEqualTo("%PDF-")
    }

    @Test
    fun `공개 주소로 서명한 읽기 URL은 한글 파일 이름으로 내려받아진다`() {
        assertThat(put(putUrl("portfolios/7/get.pdf", 2048), pdf(2048))).isEqualTo(200)
        val disposition = "attachment; filename*=UTF-8''" + URLEncoder.encode("내 포트폴리오.pdf", Charsets.UTF_8).replace("+", "%20")
        val url =
            presigner(publicEndpoint).use {
                it
                    .presignGetObject(
                        GetObjectPresignRequest
                            .builder()
                            .signatureDuration(Duration.ofMinutes(5))
                            .getObjectRequest(
                                GetObjectRequest
                                    .builder()
                                    .bucket(bucket)
                                    .key("portfolios/7/get.pdf")
                                    .responseContentDisposition(disposition)
                                    .responseContentType("application/pdf")
                                    .build(),
                            ).build(),
                    ).url()
                    .toString()
            }
        assertThat(URI.create(url).host).isEqualTo("127.0.0.1")

        val response = http.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        assertThat(response.statusCode()).isEqualTo(200)
        assertThat(response.body()).hasSize(2048)
        assertThat(response.headers().firstValue("Content-Disposition")).contains(disposition)
        val tampered =
            http.send(
                HttpRequest.newBuilder(URI.create(url.dropLast(4) + "0000")).GET().build(),
                HttpResponse.BodyHandlers.discarding(),
            )
        assertThat(tampered.statusCode()).isEqualTo(403)
    }

    @Test
    fun `버킷 CORS를 SDK로 설정하면 사전 요청에 origin별로 응답한다`() {
        s3.putBucketCors {
            it.bucket(bucket).corsConfiguration(
                CORSConfiguration
                    .builder()
                    .corsRules(
                        CORSRule
                            .builder()
                            .allowedOrigins("http://localhost:3000")
                            .allowedMethods("PUT", "GET")
                            .allowedHeaders("*")
                            .exposeHeaders("ETag")
                            .build(),
                    ).build(),
            )
        }
        val url = putUrl("portfolios/7/cors.pdf", 1024)

        fun preflight(origin: String) =
            http.send(
                HttpRequest
                    .newBuilder(URI.create(url))
                    .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                    .header("Origin", origin)
                    .header("Access-Control-Request-Method", "PUT")
                    .header("Access-Control-Request-Headers", "content-type")
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            )

        assertThat(preflight("http://localhost:3000").headers().firstValue("Access-Control-Allow-Origin")).contains("http://localhost:3000")
        assertThat(preflight("http://evil.example").headers().firstValue("Access-Control-Allow-Origin")).isEmpty
    }
}
