package de.bergform.app.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RideStoreMergeTest {
    @Test
    fun incomingApprovalEnablesAnalysisWhenOlderDuplicateWasNotApproved() {
        assertTrue(mergeAnalysisConsent(false, true))
    }

    @Test
    fun repeatedImportWithoutApprovalDoesNotRevokeExistingApproval() {
        assertTrue(mergeAnalysisConsent(true, false))
    }

    @Test
    fun twoUnapprovedSourcesStayExcluded() {
        assertFalse(mergeAnalysisConsent(false, false))
        assertFalse(mergeAnalysisConsent(null, false))
    }

    @Test
    fun exactDuplicateCanBeReimportedToGrantNewAnalysisApproval() {
        val existing = Ride(source = "FIT", sourceId = "fit:old", startEpochMs = 1L)
        val incoming = existing.copy(includeInTrainingAnalysis = true)
        assertTrue(shouldEnrichExactDuplicate(existing, incoming, isHealthRetry = false))
    }

    @Test
    fun ordinaryExactDuplicateRemainsIdempotent() {
        val existing = Ride(source = "FIT", sourceId = "fit:old", startEpochMs = 1L)
        val incoming = existing.copy(includeInTrainingAnalysis = false)
        assertFalse(shouldEnrichExactDuplicate(existing, incoming, isHealthRetry = false))
    }
}
