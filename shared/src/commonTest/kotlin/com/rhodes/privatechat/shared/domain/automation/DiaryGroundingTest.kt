package com.rhodes.privatechat.shared.domain.automation

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiaryGroundingTest {
    @Test fun noPrivateEvidence() {
        for (line in listOf("昨天和绳匠散步。", "昨天小白送了我电影票。", "昨天你陪我走回家。")) {
            assertTrue(DiaryGrounding.unsupportedUserReference(line, "小白", ""))
        }
        assertFalse(DiaryGrounding.unsupportedUserReference("我还想学会那段旋律。", "小白", ""))
        assertFalse(DiaryGrounding.unsupportedUserReference("小白问候了我。", "小白", "小白：早安"))
    }
}
