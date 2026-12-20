package com.example.subtitles;

import com.example.subtitles.util.CaptionDiagnostics;
import org.junit.Test;
import static org.junit.Assert.*;

public class CaptionDiagnosticsTest {
    @Test public void countsDroppedAudioAndTiming() {
        CaptionDiagnostics.Session session = CaptionDiagnostics.begin();
        session.captured(4000);
        session.captured(4000);
        session.captured(4000);
        session.queueDrop(4000);
        session.recognized(50, 80);
        session.recognized(150, 120);
        session.translationSubmitted();
        session.translationSubmitted();
        session.translationReplaced();
        session.translated(230, "Hola", "Hello");
        session.overlayApplied(300);
        session.finish();
        String report = session.report();
        assertTrue(report.contains("Captured: 3 chunks / 750 ms audio"));
        assertTrue(report.contains("Queue overflow: 1 chunks / 250 ms audio lost"));
        assertTrue(report.contains("Capture-to-dequeue: 100 ms avg / 150 ms max (2)"));
        assertTrue(report.contains("Vosk processing: 100 ms avg / 120 ms max (2)"));
        assertTrue(report.contains("Translation submitted: 2; replaced: 1"));
        assertTrue(report.contains("Translation completed: 1; failed: 0"));
        assertTrue(report.contains("230 ms avg / 230 ms max (1)"));
        assertTrue(report.contains("Hola"));
        assertTrue(report.contains("Hello"));
        assertTrue(report.contains("stopped"));
    }

    @Test public void reportsAudioSignalAndLanguageInferenceSeparately() {
        CaptionDiagnostics.Session session = CaptionDiagnostics.begin();
        session.capturedPcm(new short[] {0, 0, 0, 0});
        session.capturedPcm(new short[] {1000, -1000, 1000, -1000});
        session.captureStatus("recording");
        session.languageInference(null, 0, true);
        session.languageInference(null, 0, false);
        session.languageInference("es", 0.75f, false);
        String report = session.report();
        assertTrue(report.contains("Capture status: recording"));
        assertTrue(report.contains("peak 1000 / 32768; near-silent 50%"));
        assertTrue(report.contains("3 windows; 1 near-silent; 1 failed; latest es (75.0%)"));
    }

    @Test public void newSessionDoesNotInheritOldCountersOrText() {
        CaptionDiagnostics.Session old = CaptionDiagnostics.begin();
        old.captured(4000);
        old.transcript("old text");
        CaptionDiagnostics.Session fresh = CaptionDiagnostics.begin();
        old.queueDrop(4000);
        assertSame(fresh, CaptionDiagnostics.current());
        assertTrue(CaptionDiagnostics.report().contains("Captured: 0 chunks / 0 ms audio"));
        assertTrue(CaptionDiagnostics.report().contains("Queue overflow: 0 chunks"));
        assertTrue(CaptionDiagnostics.report().contains("Vosk processing: n/a"));
        assertFalse(CaptionDiagnostics.report().contains("old text"));
    }
}
