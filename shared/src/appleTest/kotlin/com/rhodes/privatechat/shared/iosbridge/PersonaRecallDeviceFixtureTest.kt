package com.rhodes.privatechat.shared.iosbridge

import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class PersonaRecallDeviceFixtureTest {
    @Test
    fun assemblesBothEnginesWithOnlyTheirAuthorizedSyntheticContext() = runBlocking {
        assertEquals("PASS recall and scope", PersonaRecallDeviceFixture.compare())
    }
}
