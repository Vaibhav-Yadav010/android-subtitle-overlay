package com.example.subtitles.view_model;

import static android.content.Context.MODE_PRIVATE;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import com.google.mlkit.nl.translate.TranslateLanguage;
import android.util.Log;

import androidx.annotation.NonNull;

import com.example.subtitles.model.audio.StreamAudioCapturer;
import com.example.subtitles.model.language.SileroLanguageDetector;
import com.example.subtitles.model.transcription.core.TaggedAudioChunk;
import com.example.subtitles.model.transcription.correction.transcriptSegment;
import com.example.subtitles.model.transcription.correction.Dictionary;
import com.example.subtitles.model.transcription.core.VoskStreamTranscriber;
import com.example.subtitles.model.transcription.core.LanguageModelManager;
import com.example.subtitles.model.transcription.correction.whisper.WhisperTranscriber;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * transcriptManager is the central class managing the transcription pipeline.
 * It handles:
 * - Capturing device audio via StreamAudioCapturer
 * - Automatic source language detection (SileroLanguageDetector)
 * - Real-time transcription (VoskStreamTranscriber)
 * - Optional "smart correction" using WhisperTranscriber and dictionary-based correction
 *
 * This class is implemented as a singleton to ensure a single shared transcription pipeline.
 */
public class transcriptManager {

    //// Audio capture parameters
    public static final int sampleRate = 16000;

    /// Tag used for logging
    private static final String TAG = "transcriptManager";

    /// Singleton instance
    private static volatile transcriptManager instance;

    /// Application context
    private final Context context;

    /// Captures the audio from the device
    private final StreamAudioCapturer capturer;

    /// Language identification detector for automatic source language detection
    private final SileroLanguageDetector lidDetector;

    /// Atomic flag to track whether the transcription pipeline is running
    private final AtomicBoolean running;

    /// Mapping of supported translation languages (used to validate changes)
    private final JSONObject googleLangMap;
    /// Vosk-based transcription engine
    private final VoskStreamTranscriber transcriber;

    /// Lock for synchronizing access to Vosk transcription history
    private final Object lockVoskHistory = new Object();

    /// Keeps the recent transcription segments from Vosk
    private final List<transcriptSegment> voskHistory = new ArrayList<>();

    /// Dictionary for smart correction of transcriptions
    private final Dictionary dictionary;

    /// Flags and state variables
    private final Handler languageHandler = new Handler(Looper.getMainLooper());
    private volatile boolean statusSrcLangDetected = true;
    private volatile String srcLang;                // language of the active Vosk model
    private volatile String configuredSource = "";
    private volatile String autoConfirmedLang = "";
    private volatile long languageModeEpoch;
    private String lastDetectedLanguage = "";
    private String failedLanguage = "";
    private long retryAfterMs;
    private volatile Listener listener;
    private boolean captureStartPending = false;

    /**
     * Whisper-based transcription for large audio windows and optional correction
     * - whisperCorrection: whether to enable runtime correction
     * - chunckCounter: tracks number of audio chunks appended to Whisper
     * - resetVoskHistory: indicates whether Vosk history should be cleared after Whisper processing
     */
    private boolean whisperCorrection = false;
    private int chunckCounter = 0;
    private WhisperTranscriber whisperT;
    private boolean resetVoskHistory = false;


    /**
     * Private constructor initializes the transcription pipeline:
     * - Sets up audio capture
     * - Initializes language identification
     * - Configures Vosk transcription listener
     *
     * @param context       Application context
     * @param srcL          Initial source language code
     * @param googleLangMap Supported translation languages
     */
    private transcriptManager(Context context, String srcL, JSONObject googleLangMap) {
        this.googleLangMap = googleLangMap;
        this.context = context.getApplicationContext();
        this.running = new AtomicBoolean(false);
        this.dictionary = Dictionary.getInstance();
        // Initialize audio capture
        this.capturer = StreamAudioCapturer.getInstance(context, sampleRate);

        this.srcLang = srcL;
        // Initialize Vosk transcription engine
        this.transcriber = VoskStreamTranscriber.getInstance(context);
        // Initialize language identification detector
        SileroLanguageDetector tempDetector = null;
        try {
            tempDetector = new SileroLanguageDetector(context, sampleRate);
        } catch (Exception e) {
            Log.e(TAG, "LID initialization failed", e);
            notifyError("LID initialization Error: " + e.getMessage());
        }
        this.lidDetector = tempDetector;
        // Set up audio capture listener
        this.capturer.setOnAudioCaptureListener(new StreamAudioCapturer.OnAudioCaptureListener() {
            @Override
            public void onAudioChunk(short[] pcm, int length) {
                try {
                    if (!running.get()) return;

                    // Wrap captured audio chunk into TaggedAudioChunk
                    TaggedAudioChunk chunk = new TaggedAudioChunk(Arrays.copyOf(pcm, length), (long) chunckCounter * StreamAudioCapturer.chunkSizeMs);
                    // Never run language inference synchronously before delivering audio to Vosk.
                    transcriber.acceptAudio(chunk);
                    if (lidDetector != null && statusSrcLangDetected) {
                        final long epoch = languageModeEpoch;
                        lidDetector.acceptChunk(chunk.getFloatAudio(), detected ->
                                languageHandler.post(() -> {
                                    if (running.get() && statusSrcLangDetected && epoch == languageModeEpoch) {
                                        handleDetectedLanguage(detected);
                                    }
                                }));
                    }

                    // Append to WhisperTranscriber if smart correction enabled
                    if (whisperT != null && whisperCorrection) {
                        whisperT.appendAudio(chunk.getFloatAudio());
                    }
                    chunckCounter += 1;
                } catch (Exception e) {
                    notifyError("Audio Chunk Error: " + e.getMessage());
                }
            }

            @Override
            public void onCaptureBlockedDetected() {
                // Audio capture is blocked by the system or app overlay
                // Pipeline continues, but notify overlay if needed
            }
        });


        // Set Vosk transcription listener
        this.transcriber.setListener(new VoskStreamTranscriber.Listener() {
            @Override
            public void onTranscriptionUpdate(String lastSourceSentence, String fullText) {
                if (!running.get()) return;
                // Do not pass text from an old or unconfirmed language to translation.
                if (statusSrcLangDetected ? !srcLang.equals(autoConfirmedLang) : !srcLang.equals(configuredSource)) return;
                // Apply dictionary-based correction if enabled
                String sub = fullText;
                if (whisperCorrection) {
                    sub = dictionary.getCorrection(srcLang, fullText);
                }
                if (listener != null) {
                    listener.onTranscriptionUpdate(lastSourceSentence, sub);
                }
            }

            @Override
            public void onFinalResult(transcriptSegment seg) {
                // Only relevant when Whisper-based correction is enabled
                if (!whisperCorrection) return;
                if (resetVoskHistory) {
                    resetVoskHistory = false;
                    return;
                }
                synchronized (lockVoskHistory) {
                    voskHistory.add(seg);
                }
            }

            @Override
            public void onError(Exception e) {
                if (!running.get()) return;
                captureStartPending = false;
                running.set(false);
                ++languageModeEpoch;
                if (lidDetector != null) lidDetector.stop();
                try {
                    capturer.stop(false);
                } catch (Exception stopError) {
                    Log.w(TAG, "Failed to stop audio capture after Vosk error", stopError);
                }
                notifyError("Vosk Error: " + e.getMessage());
            }

            @Override
            public void onModelChange(String newLang, String modelPath) {
                if (!running.get() || newLang.isEmpty()) return;
                srcLang = newLang;
                if (newLang.equals(failedLanguage)) failedLanguage = "";
                if (listener != null && (statusSrcLangDetected ? newLang.equals(autoConfirmedLang) : newLang.equals(configuredSource))) {
                    listener.onModelTranscriptChange(newLang);
                }
                if (captureStartPending) {
                    captureStartPending = false;
                    boolean started = capturer.start();
                    if (!started) {
                        running.set(false);
                        transcriber.stop();
                        Log.w(TAG, "Audio capture failed to start after Vosk became ready");
                        notifyError("Audio capture failed to start");
                        return;
                    }
                    Log.i(TAG, "Audio capture started after Vosk became ready");
                }

            }

            @Override
            public void onModelSwitchFailed(String language, Exception error) {
                if (!running.get()) return;
                failedLanguage = language;
                retryAfterMs = SystemClock.elapsedRealtime() + 15000L;
                if (captureStartPending) {
                    captureStartPending = false;
                    running.set(false);
                    notifyError("Unable to load speech model " + language + ": " + error.getMessage());
                } else if (listener != null) {
                    listener.onLanguageStatus("Could not load speech model: " + language
                            + (statusSrcLangDetected ? " — will retry" : " — choose a language or restart"));
                }
            }
        });
    }

    /**
     * Returns the singleton instance of transcriptManager.
     * Thread-safe double-checked locking.
     */
    public static transcriptManager getInstance(Context context, String srcLang, JSONObject googleLangMap) {
        if (instance == null) {
            synchronized (transcriptManager.class) {
                if (instance == null) {
                    instance = new transcriptManager(context, srcLang, googleLangMap);
                }
            }
        }
        return instance;
    }
    /**
     * Initializes WhisperTranscriber for smart correction
     */
    private void initializeWhisper() {
        try {
            this.whisperT = WhisperTranscriber.getInstance(context);
            this.whisperT.setListener(new WhisperTranscriber.Whisperlistener() {
                @Override
                public void onResult(@NonNull List<transcriptSegment> segments, boolean proformReset) {
                    resetVoskHistory = proformReset;
                    chunckCounter = 0;
                    if (segments.isEmpty()) return;

                    String newLang = whisperT.getCurrentLang();
                    Log.d(TAG, " Whisper language: " + newLang);

                    // Determine time window of Whisper segments
                    long startW = segments.get(0).getStart();
                    long endW = segments.get(segments.size() - 1).getEnd();

                    Log.d(TAG, " Whisper Result:");
                    for (transcriptSegment seg : segments) {
                        seg.normalize();
                        Log.d(TAG, " [" + seg.getStart() + " - " + seg.getEnd() + " ms] " + seg.getSentence());
                    }
                    Log.d(TAG, " Whisper time window: [" + startW + " - " + endW + "] ms");


                    // Split Vosk segments into matching and leftover segments for correction
                    List<transcriptSegment> toProcess = new ArrayList<>();
                    List<transcriptSegment> leftover = new ArrayList<>();
                    synchronized (lockVoskHistory) {
                        for (transcriptSegment v : voskHistory) {
                            v.normalize();
                            if (v.getStart() >= startW - StreamAudioCapturer.chunkSizeMs && v.getEnd() <= endW + 1000L) {
                                toProcess.add(v);
                            } else {
                                Log.d(TAG, "Vosk LeftOver:");
                                Log.d(TAG, "--- [" + v.getStart() + " - " + v.getEnd() + " ms] " + v.getSentence());
                                v.voskAjustTime(); // -30 sec (whisper audio window)
                                leftover.add(v);
                            }
                        }
                        voskHistory.clear();
                        if (!proformReset) {
                            voskHistory.addAll(leftover);
                        }
                    }

                    Log.d(TAG, " Matched Vosk Segments:");
                    for (transcriptSegment v : toProcess) {
                        Log.d(TAG, " [" + v.getStart() + " - " + v.getEnd() + " ms] " + v.getSentence());
                    }

                    // Update dictionary with corrected segments
                    dictionary.addCorrections(srcLang, toProcess, segments);

                }

                @Override
                public void onError(@NonNull Exception e) {
                    notifyError("Whisper Error: " + e.getMessage());
                }
            });
            this.whisperT.start();
            whisperCorrection = true;
        } catch (Exception e) {
            whisperCorrection = false;
            Log.e(TAG, "whisperT initialization failed", e);
        }
    }
    /**
     * Validates a newly detected language before switching transcription models.
     */
    private synchronized void handleDetectedLanguage(String detected) {
        if (!running.get() || !statusSrcLangDetected || detected == null || detected.isEmpty()) return;
        String mapped = googleLangMap.optString(detected, detected);
        boolean changedDetection = !detected.equals(lastDetectedLanguage);
        lastDetectedLanguage = detected;
        if (changedDetection && listener != null) listener.onLanguageDetected(detected);
        final boolean speechSupported;
        try {
            speechSupported = LanguageModelManager.getInstance(context).isLanguageSupported(mapped);
        } catch (java.io.IOException e) {
            Log.e(TAG, "Unable to read supported speech models", e);
            autoConfirmedLang = "";
            transcriber.switchLanguageAsync(srcLang);
            if (listener != null) listener.onLanguageStatus("Unable to read speech model list");
            return;
        }
        if (!speechSupported || !TranslateLanguage.getAllLanguages().contains(mapped)) {
            if (!autoConfirmedLang.isEmpty() || changedDetection) {
                autoConfirmedLang = "";
                transcriber.switchLanguageAsync(srcLang);
                if (listener != null) listener.onLanguageStatus("Unsupported spoken language: " + detected);
            }
            return;
        }

        boolean changed = !mapped.equals(autoConfirmedLang);
        autoConfirmedLang = mapped;
        if (mapped.equals(srcLang)) {
            // Cancel a different pending switch if the detected language returned to the active model.
            transcriber.switchLanguageAsync(mapped);
            if (changed && listener != null) listener.onModelTranscriptChange(mapped);
            return;
        }
        if (mapped.equals(failedLanguage) && SystemClock.elapsedRealtime() < retryAfterMs) return;
        if (changed || mapped.equals(failedLanguage)) {
            if (listener != null) listener.onLanguageChange(mapped);
            if (whisperCorrection) dictionary.clear();
            failedLanguage = "";
        }
        // Vosk coalesces duplicate pending requests; a failed request may be retried.
        transcriber.switchLanguageAsync(mapped);
    }

    /**
     * Sets pipeline parameters from SharedPreferences
     */
    public synchronized void setParmeters() {
        if (!running.get()) {
            Log.i(TAG, "not started (running) yet there is no need to do it now...");
            return;
        }
        SharedPreferences prefs = context.getSharedPreferences("subrima_prefs", MODE_PRIVATE);
        String tempSrc = prefs.getString("pref_source_lang", "auto");
        boolean tempCorrectionMode = prefs.getBoolean("pref_smart_correction", false);
        if (!tempSrc.equals(configuredSource)) {
            configuredSource = tempSrc;
            ++languageModeEpoch;
            autoConfirmedLang = "";
            lastDetectedLanguage = "";
            failedLanguage = "";
            retryAfterMs = 0L;
            statusSrcLangDetected = "auto".equals(tempSrc);
            if (lidDetector != null) lidDetector.stop();
            if (statusSrcLangDetected) {
                if (lidDetector == null && listener != null) listener.onLanguageStatus("Auto detection unavailable — select a source language");
                else if (listener != null) listener.onLanguageStatus("Detecting language…");
                // Start with a resident/default model, but suppress its captions until detection confirms it.
                transcriber.switchLanguageAsync(srcLang.isEmpty() ? "en" : srcLang);
            } else {
                if (listener != null) listener.onLanguageChange(tempSrc);
                transcriber.switchLanguageAsync(tempSrc);
                if (!captureStartPending && tempSrc.equals(srcLang) && listener != null) listener.onModelTranscriptChange(srcLang);
            }
        }
        // Reset history and counters
        resetVoskHistory = false;
        chunckCounter = 0;
        dictionary.clear();
        synchronized (lockVoskHistory) {
            voskHistory.clear();
        }
        // Initialize or stop Whisper based on correction preference
        if (tempCorrectionMode) {
            if (whisperT == null) {
                initializeWhisper();
            } else {
                this.whisperT.start();
                whisperCorrection = true;
            }
        } else {
            if (whisperT != null) {
                whisperT.stop(() -> {
                    Log.i(TAG, "WhisperTranscriber fully stopped");
                });
            }
            whisperCorrection = false;
        }

    }
    /**
     * Starts the transcription pipeline
     */
    public synchronized boolean start() {
        if (running.getAndSet(true)) {
            Log.i(TAG, "Already running");
            return false;
        }
        captureStartPending = true;
        configuredSource = "";
        setParmeters();
        return true;
    }
    /**
     * Stops the transcription pipeline
     */
    public synchronized void stop() {
        running.set(false);
        ++languageModeEpoch;
        captureStartPending = false;
        configuredSource = "";
        autoConfirmedLang = "";
        if (lidDetector != null) lidDetector.stop();
        capturer.stop(false);
        transcriber.stop();
        if (srcLang.isEmpty()) {
            srcLang = "en";
        }

        if (whisperCorrection) {
            resetVoskHistory = false;
            chunckCounter = 0;
            if (whisperT != null) {
                whisperT.stop(() -> {
                    Log.i(TAG, "WhisperTranscriber fully stopped");
                });
            }
            dictionary.clear();
            synchronized (lockVoskHistory) {
                voskHistory.clear();
            }
        }
    }
    /**
     * Cleans up all resources and stops the pipeline completely
     */
    public synchronized void close() {
        stop();
        StreamAudioCapturer.destroyInstance();
        if (lidDetector != null) {
            try {
                lidDetector.close();
            } catch (Exception e) {
                Log.w(TAG, "Error closing LID", e);
            }
        }
        transcriber.destroy();
        if (whisperT != null) {
            whisperT.close();
            whisperT = null;
        }
        synchronized (lockVoskHistory) {
            voskHistory.clear();
        }
        listener = null;
        synchronized (transcriptManager.class) {
            if (instance == this) {
                instance = null;
            }
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    private void notifyError(String error) {
        if (listener != null) {
            listener.onError(new Exception(error));
        }
    }

    public interface Listener {
        void onTranscriptionUpdate(String lastSourceSentence, String fullText);
        void onFinalResult(transcriptSegment seg);
        void onLanguageDetected(String lang);
        void onLanguageChange(String lang);
        void onLanguageStatus(String status);
        void onModelTranscriptChange(String lang);
        void onError(Exception e);
    }
}