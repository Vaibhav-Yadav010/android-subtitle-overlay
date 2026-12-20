package com.example.subtitles;

import com.example.subtitles.model.language.LanguageCandidateTracker;
import com.example.subtitles.model.transcription.core.LanguageSwitchGate;
import org.junit.Test;
import static org.junit.Assert.*;

public class AutoLanguageStateTest {
    @Test public void initialEnglishIsConfirmedRatherThanAssumed() {
        LanguageCandidateTracker tracker = new LanguageCandidateTracker(0.4f, 2);
        assertEquals("", tracker.observe("en", 0.9f));
        assertEquals("en", tracker.observe("en", 0.9f));
    }

    @Test public void lowConfidenceAndSilenceInterruptConfirmation() {
        LanguageCandidateTracker tracker = new LanguageCandidateTracker(0.4f, 2);
        assertEquals("", tracker.observe("es", 0.9f));
        assertEquals("", tracker.observe("es", 0.2f));
        assertEquals("", tracker.observe("es", 0.9f));
        assertEquals("", tracker.observe(null, 0));
        assertEquals("", tracker.observe("es", 0.9f));
        assertEquals("es", tracker.observe("es", 0.9f));
        tracker.reset();
        assertEquals("", tracker.observe("es", 0.9f));
    }

    @Test public void differentLanguageNeedsItsOwnConfirmation() {
        LanguageCandidateTracker tracker = new LanguageCandidateTracker(0.4f, 2);
        assertEquals("", tracker.observe("es", 0.9f));
        assertEquals("", tracker.observe("fr", 0.9f));
        assertEquals("fr", tracker.observe("fr", 0.9f));
    }

    @Test public void duplicateDetectionCannotInvalidateOngoingDownload() {
        LanguageSwitchGate gate = new LanguageSwitchGate();
        long download = gate.request("es", "en");
        assertNotEquals(LanguageSwitchGate.IGNORE, download);
        assertEquals(LanguageSwitchGate.IGNORE, gate.request("es", "en"));
        assertTrue(gate.isCurrent(download));
        gate.complete(download);
        assertNotEquals(LanguageSwitchGate.IGNORE, gate.request("es", "en"));
    }

    @Test public void newLanguageSupersedesOldAndStopCancelsPending() {
        LanguageSwitchGate gate = new LanguageSwitchGate();
        long spanish = gate.request("es", "en");
        long french = gate.request("fr", "en");
        assertFalse(gate.isCurrent(spanish));
        assertTrue(gate.isCurrent(french));
        gate.complete(spanish);
        assertEquals(LanguageSwitchGate.IGNORE, gate.request("fr", "en"));
        gate.cancel();
        assertFalse(gate.isCurrent(french));
        assertNotEquals(LanguageSwitchGate.IGNORE, gate.request("fr", ""));
    }

    @Test public void returnToActiveLanguageCancelsPendingSwitch() {
        LanguageSwitchGate gate = new LanguageSwitchGate();
        long pending = gate.request("es", "en");
        assertEquals(LanguageSwitchGate.IGNORE, gate.request("en", "en"));
        assertFalse(gate.isCurrent(pending));
    }
}
