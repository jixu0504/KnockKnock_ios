package com.rhodes.privatechat.shared.domain.chat

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SessionContinuityTest {
    @Test fun newSceneDoesNotCarryTranscriptOrLongTermRecognition() {
        val p = SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.NEW_SCENE, "jiayin", "session-new"))
        assertNull(p.historySessionId); assertFalse(p.inheritLongTerm); assertFalse(p.includeCompletedSharedExperiences)
        assertTrue(p.preserveSourcePermissions); assertTrue(p.preserveRevocations); assertTrue(p.isCrossOperatorSafe)
    }
    @Test fun inheritLongTermCarriesCompletedExperiencesWithoutCopyingTranscript() {
        val p = SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.INHERIT_LONG_TERM, "jiayin", "new", "old"))
        assertNull(p.historySessionId); assertTrue(p.inheritLongTerm); assertTrue(p.includeCompletedSharedExperiences)
        assertTrue(p.preserveSourcePermissions); assertTrue(p.preserveRevocations); assertEquals("jiayin", p.operatorId)
    }
    @Test fun continueOriginalKeepsOnlySameSessionHistory() {
        val p = SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.CONTINUE_ORIGINAL, "jiayin", "old", "old"))
        assertEquals("old", p.historySessionId); assertTrue(p.inheritLongTerm); assertTrue(p.includeCompletedSharedExperiences); assertTrue(p.isCrossOperatorSafe)
    }
    @Test fun invalidSourceAndBlankIdsAreRejected() {
        assertFailsWith<IllegalArgumentException> { SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.NEW_SCENE, "", "s")) }
        assertFailsWith<IllegalArgumentException> { SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.CONTINUE_ORIGINAL, "c", "s")) }
        assertFailsWith<IllegalArgumentException> { SessionContinuityPlanner.plan(SessionContinuityRequest(SessionContinuityMode.NEW_SCENE, "c", "s", "old")) }
    }
}
