package com.example.subtitles.util;

import java.util.Locale;

/**
 * In-memory measurements for the experimental build. No files, network traffic,
 * audio recordings or new log output. A new captioning session resets the report.
 */
public final class CaptionDiagnostics {
    private static volatile Session current;

    private CaptionDiagnostics() {}

    public static Session begin() {
        Session session = new Session();
        current = session;
        return session;
    }

    public static Session current() {
        return current;
    }

    public static String report() {
        Session session = current;
        return session == null ? "No caption session yet. Start captioning, then refresh this report." : session.report();
    }

    public static long elapsedMs(long sinceNanos) {
        return Math.max(0L, (System.nanoTime() - sinceNanos) / 1_000_000L);
    }

    public static final class Session {
        private final long startNanos = System.nanoTime();
        private long durationMs = -1;
        private long capturedChunks, capturedSamples, queueDrops, droppedSamples;
        private long unavailableChunks, unavailableSamples, recognizedChunks;
        private long measuredSamples, nearSilentSamples, squaredSamples;
        private int peakSample;
        private long lidWindows, lidSilent, lidFailed;
        private String lidCandidate = "none";
        private float lidConfidence;
        private String captureStatus = "waiting for audio";
        private long transcriptUpdates, translationSubmitted, translationReplaced;
        private long translationCompleted, translationFailed;
        private final Timing captureToDequeue = new Timing();
        private final Timing recognition = new Timing();
        private final Timing translation = new Timing();
        private final Timing overlay = new Timing();
        private String detectedLanguage = "not confirmed";
        private String activeLanguage = "not confirmed";
        private String languageStatus = "starting";
        private String latestSource = "";
        private String latestTranslationInput = "";
        private String latestTranslation = "";

        public synchronized void detectedLanguage(String language) { detectedLanguage = tail(language); }
        public synchronized void activeLanguage(String language) { activeLanguage = tail(language); languageStatus = "ready"; }
        public synchronized void languageStatus(String status) { languageStatus = tail(status); }

        public synchronized void captured(int samples) {
            capturedChunks++;
            capturedSamples += Math.max(0, samples);
        }

        /** Measure only aggregate PCM levels; no audio data is retained. */
        public synchronized void capturedPcm(short[] pcm) {
            captured(pcm.length);
            if (pcm.length == 0) return;
            long squares = 0;
            int peak = 0;
            for (short sample : pcm) {
                int value = sample;
                squares += (long) value * value;
                peak = Math.max(peak, Math.abs(value));
            }
            measuredSamples += pcm.length;
            squaredSamples += squares;
            peakSample = Math.max(peakSample, peak);
            if (Math.sqrt((double) squares / pcm.length) < 32.768) nearSilentSamples += pcm.length;
        }

        public synchronized void captureStatus(String status) { captureStatus = tail(status); }

        public synchronized void languageInference(String candidate, float confidence, boolean silent) {
            lidWindows++;
            if (silent) {
                lidSilent++;
                lidCandidate = "near-silent input";
                lidConfidence = 0f;
            } else if (candidate == null || candidate.isEmpty() || !Float.isFinite(confidence)) {
                lidFailed++;
                lidCandidate = "inference failed";
                lidConfidence = 0f;
            } else {
                lidCandidate = tail(candidate);
                lidConfidence = confidence;
            }
        }

        private String signalSummary() {
            if (measuredSamples == 0) return "n/a";
            double rms = Math.sqrt((double) squaredSamples / measuredSamples);
            return String.format(Locale.US, "%.1f dBFS RMS; peak %d / 32768; near-silent %d%%",
                    20 * Math.log10(Math.max(rms / 32768.0, 1e-6)),
                    peakSample, 100 * nearSilentSamples / measuredSamples);
        }

        public synchronized void queueDrop(int samples) {
            queueDrops++;
            droppedSamples += Math.max(0, samples);
        }

        public synchronized void unavailable(int samples) {
            unavailableChunks++;
            unavailableSamples += Math.max(0, samples);
        }

        public synchronized void recognized(long captureToDequeueMs, long recognitionMs) {
            recognizedChunks++;
            captureToDequeue.add(captureToDequeueMs);
            recognition.add(recognitionMs);
        }

        public synchronized void transcript(String source) {
            transcriptUpdates++;
            latestSource = tail(source);
        }

        public synchronized void translationSubmitted() { translationSubmitted++; }
        public synchronized void translationReplaced() { translationReplaced++; }

        public synchronized void translated(long milliseconds, String input, String output) {
            translationCompleted++;
            translation.add(milliseconds);
            latestTranslationInput = tail(input);
            latestTranslation = tail(output);
        }

        public synchronized void translationFailed(long milliseconds) {
            translationFailed++;
        }

        public synchronized void overlayApplied(long milliseconds) { overlay.add(milliseconds); }

        public synchronized void finish() {
            if (durationMs < 0) durationMs = elapsedMs(startNanos);
        }

        private static String tail(String value) {
            if (value == null) return "";
            return value.length() <= 300 ? value : "…" + value.substring(value.length() - 300);
        }

        // Audio capture format is 16,000 PCM samples per second, mono.
        private static long audioMs(long samples) { return samples * 1000L / 16000L; }

        public synchronized String report() {
            long elapsed = durationMs < 0 ? elapsedMs(startNanos) : durationMs;
            return String.format(Locale.US,
                    "Session: %s (%d s)\n" +
                    "Detected language: %s; ready language: %s\n" +
                    "Language status: %s\n" +
                    "Captured: %d chunks / %d ms audio\n" +
                    "Capture status: %s\n" +
                    "PCM signal: %s\n" +
                    "Language inference: %d windows; %d near-silent; %d failed; latest %s (%.1f%%)\n" +
                    "Queue overflow: %d chunks / %d ms audio lost\n" +
                    "Recognizer unavailable: %d chunks / %d ms audio\n" +
                    "Recognized: %d chunks\n" +
                    "Capture-to-dequeue: %s\n" +
                    "Vosk processing: %s\n" +
                    "Transcript updates: %d\n" +
                    "Translation submitted: %d; replaced: %d\n" +
                    "Translation completed: %d; failed: %d\n" +
                    "Successful translation callback wait: %s\n" +
                    "Overlay scheduling (all text updates): %s\n\n" +
                    "Latest source:\n%s\n\nLast translation input:\n%s\n\nLast translation result:\n%s",
                    durationMs < 0 ? "running" : "stopped", elapsed / 1000,
                    detectedLanguage, activeLanguage, languageStatus,
                    capturedChunks, audioMs(capturedSamples), captureStatus, signalSummary(),
                    lidWindows, lidSilent, lidFailed, lidCandidate, lidConfidence * 100f,
                    queueDrops, audioMs(droppedSamples),
                    unavailableChunks, audioMs(unavailableSamples), recognizedChunks,
                    captureToDequeue.describe(), recognition.describe(), transcriptUpdates,
                    translationSubmitted, translationReplaced, translationCompleted, translationFailed,
                    translation.describe(), overlay.describe(),
                    latestSource, latestTranslationInput, latestTranslation);
        }
    }

    private static final class Timing {
        long count, total, max;

        void add(long milliseconds) {
            long value = Math.max(0, milliseconds);
            count++;
            total += value;
            max = Math.max(max, value);
        }

        String describe() {
            return count == 0 ? "n/a" : String.format(Locale.US, "%d ms avg / %d ms max (%d)", total / count, max, count);
        }
    }
}
