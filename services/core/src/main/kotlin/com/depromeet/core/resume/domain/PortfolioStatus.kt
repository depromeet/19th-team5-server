package com.depromeet.core.resume.domain

/** 포트폴리오 업로드 상태. `PENDING`은 서류가 아니다. 완료를 확인한 `COMPLETE`만 서류로 센다 (docs/design/resume.md 「포트폴리오」) */
enum class PortfolioStatus {
    PENDING,
    COMPLETE,
}
