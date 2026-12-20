package com.rhodes.privatechat.shared.iosbridge

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

class ScopedRecallNativeTest {
    @Test fun offlineCompleteRequests() = runBlocking {
        assertEquals("PASS recall and scope", withTimeout(60_000) { PersonaRecallDeviceFixture.compare() })
    }
}
