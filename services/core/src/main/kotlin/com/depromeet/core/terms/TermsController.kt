package com.depromeet.core.terms

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

@RestController
class TermsController(
    private val privacyTerms: PrivacyTerms,
) : TermsApi {
    @GetMapping("/api/v1/terms/privacy")
    override fun privacy(): PrivacyTermsResponse = PrivacyTermsResponse(privacyTerms.version, privacyTerms.content)
}
