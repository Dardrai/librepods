package me.kavishdevar.librepods.shizuku

import org.junit.Assert.*
import org.junit.Test

class OwnedMediaPauseTest {
    @Test fun onlyTheAcknowledgedOwnedPauseCanResume() {
        val claim = PauseClaim()
        assertFalse(claim.mayResume())
        claim.observe(true)
        assertTrue(claim.mayResume())
        claim.observe(false)
        claim.observe(true)
        assertFalse("A newer play/pause must not restore an old resume permission", claim.mayResume())
    }

    @Test fun anUnrelatedPlaybackChangeBeforeOurPauseCannotBeOwned() {
        val claim = PauseClaim()
        claim.observe(false)
        claim.observe(true)
        assertFalse(claim.mayResume())
    }

    @Test fun reinsertionAfterDispatchDoesNotDiscardThePauseReceipt() {
        val claim = PauseClaim()
        var removed = true
        assertTrue(claim.request({ removed }) {
            removed = false
            claim.observe(true)
        })
        assertFalse(removed)
        assertTrue(claim.mayResume())
        claim.observe(false)
        assertFalse(claim.mayResume())
    }

    @Test fun reinsertionBeforeDispatchAndEarlierPlayerChangesPreventPause() {
        val claim = PauseClaim()
        assertFalse(claim.request({ false }) { fail("Already worn") })
        claim.observe(true)
        assertFalse(claim.request({ true }) { fail("Player already paused") })
    }

    @Test fun playerChangeDuringPauseRevokesTheReceipt() {
        val claim = PauseClaim()
        assertFalse(claim.request({ true }) {
            claim.observe(false)
            claim.observe(true)
        })
        assertFalse(claim.mayResume())
    }
}
