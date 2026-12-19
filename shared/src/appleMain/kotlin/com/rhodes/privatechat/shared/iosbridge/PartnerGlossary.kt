package com.rhodes.privatechat.shared.iosbridge

import com.rhodes.privatechat.shared.domain.plf.PlfAppleResourceLoader
import com.rhodes.privatechat.shared.knowledge.PrivateGlossary

// Same static framework resource lookup as PLF. Fail closed on a missing or malformed bundle.
internal val partnerGlossary: PrivateGlossary? by lazy {
    runCatching {
        PlfAppleResourceLoader.read("PartnerGlossary.tsv")?.let { PrivateGlossary.parse(it) }
    }.getOrNull()
}
