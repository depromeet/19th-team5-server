package com.depromeet.core.notice.web

import com.depromeet.core.notice.domain.Notice
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

@Schema(description = "공지 한 건. 시각은 RFC 3339 UTC")
data class NoticeResponse(
    @field:Schema(example = "7")
    val id: Long,
    @field:Schema(example = "11.21 (토) 02-04시 새벽 점검 안내")
    val title: String,
    @field:Schema(example = "서비스 안정화를 위해 점검을 진행합니다.")
    val content: String,
    @field:Schema(description = "고정 여부. 고정된 공지 중 최신 1건이 배너가 된다", example = "true")
    val pinned: Boolean,
    @field:Schema(description = "작성일", example = "2026-11-20T03:00:00Z")
    val createdAt: Instant,
) {
    companion object {
        fun from(notice: Notice) =
            NoticeResponse(
                id = checkNotNull(notice.id),
                title = notice.title,
                content = notice.content,
                pinned = notice.pinned,
                createdAt = notice.createdAt,
            )
    }
}

@Schema(description = "로비 공지 배너. 공지가 하나도 없으면 `notice`가 null")
data class NoticeBannerResponse(
    @field:Schema(nullable = true)
    val notice: NoticeResponse?,
)

@Schema(description = "공지 목록. 최신순, 없으면 빈 배열")
data class NoticeListResponse(
    val items: List<NoticeResponse>,
)

/** 값 규칙은 서비스에서 검사한다. 여기서는 빠진 칸만 거른다 */
data class CreateNoticeRequest(
    @field:NotNull
    @field:Schema(description = "제목. 보이는 글자 1~50자, 한 줄", example = "11.21 (토) 02-04시 새벽 점검 안내")
    val title: String?,
    @field:NotNull
    @field:Schema(description = "본문. 보이는 글자 1~2,000자, 줄바꿈 허용", example = "서비스 안정화를 위해 점검을 진행합니다.")
    val content: String?,
    @field:Schema(description = "고정 여부. 없으면 false", example = "false")
    val pinned: Boolean? = null,
)

@Schema(description = "수정할 값. 보낸 필드만 바뀐다. 하나도 없으면 400")
data class ChangeNoticeRequest(
    @field:Schema(description = "제목. 보이는 글자 1~50자, 한 줄")
    val title: String? = null,
    @field:Schema(description = "본문. 보이는 글자 1~2,000자, 줄바꿈 허용")
    val content: String? = null,
    @field:Schema(description = "고정 여부. true면 고정, false면 해제")
    val pinned: Boolean? = null,
)
