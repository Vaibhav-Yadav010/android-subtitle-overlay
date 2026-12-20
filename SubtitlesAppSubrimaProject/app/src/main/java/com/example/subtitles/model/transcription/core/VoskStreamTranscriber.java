package com.example.subtitles.model.transcription.core;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.example.subtitles.model.audio.StreamAudioCapturer;
import com.example.subtitles.util.CaptionDiagnostics;
import com.example.subtitles.model.speaker.SpeakerChangeDetector;
import com.example.subtitles.model.transcription.core.TaggedAudioChunk;
import com.example.subtitles.model.transcription.correction.transcriptSegment;
import com.example.subtitles.model.transcription.core.LanguageModelManager;
import com.example.subtitles.view_model.MainPipeline;
import com.example.subtitles.view_model.transcriptManager;


import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * ================================================================
 * VoskStreamTranscriber
 * ================================================================
 *
 * Performs real-time speech-to-text transcription using Vosk's
 * streaming recognizer.
 *
 * Key responsibilities:
 *  - Load and switch language models dynamically
 *  - Accept raw audio chunks
 *  - Run recognition on a background worker thread
 *  - Detect silence and speaker changes
 *  - Produce partial and final subtitle updates
 *
 * Designed as a thread-safe Singleton.
 */
public class VoskStreamTranscriber {
    /** Logging tag */
    private static final String TAG = "VoskStreamTranscriber";

    /** Hard fallback reset after this time (ms) */
    private static final long MAX_RESET_INTERVAL = 60_000; // 60 seconds

    /** Silence threshold that triggers smart reset */
    private static final long MAX_SILENCE_MS = 3000;

    /**
     * Languages that do NOT use whitespace between words.
     * For these languages we treat characters as units.
     */
    public static final Set<String> NOSPACE_LANGS = Set.of(
            "zh", "zh-CN", "zh-TW", "zh-HK",
            "ja", "th", "lo", "km", "my", "bo"
    );
    /** Singleton instance */
    private static volatile VoskStreamTranscriber instance;

    /** Application context */
    private final Context context;

    /** Audio sample rate */
    private final float sampleRate;

    /** Handler for delivering callbacks on UI thread */
    private final Handler mainHandler;

    /** Queue of audio chunks awaiting transcription */
    private final BlockingQueue<TaggedAudioChunk> audioQueue;

    /** Indicates if worker thread is active */
    private final AtomicBoolean running;
    /** Holds current subtitle line */
    private final StringBuilder transcriptSubtitles = new StringBuilder();

    /** Synchronization lock for recognizer access */
    private final Object lock = new Object();

    /** Generation of the latest language-switch request. */
    private final LanguageSwitchGate switchGate = new LanguageSwitchGate();

    /** True after destroy() has begun; prevents stale async work from reviving the instance. */
    private boolean destroyed = false;

    /** Executor used for async model switching */
    private ExecutorService switchExecutor = Executors.newSingleThreadExecutor();

    /** Active Vosk model */
    private Model model;
    /** Active recognizer */
    private Recognizer recognizer;

    /** Background worker thread */
    private volatile Thread workerThread;

    /** Current ISO language code */
    private String currentLang = "";

    /** Absolute path of current model */
    private String modelPath = "";

    /** Last subtitle sent to UI */
    private String lastNotified = "";

    /** Last raw sentence before trimming */
    private String lastNotifiedUnModify = "";

    /** Timestamp of last reset */
    private long lastResetTime = System.currentTimeMillis();

    /** Timestamp when last word was detected */
    private long lastWordDetectedTime = System.currentTimeMillis();

    /** Accumulated finalized sentence */
    private String lastSourceSentence = "";

    /** UI listener */
    private Listener listener;
    /** Indicates whether last reset recreated recognizer */
    private boolean lastResetWasFull = true;

    /** True if current language is character-based */
    private boolean specialLanguageNotSpacedOut = false;

    /** Speaker change detector */
    private SpeakerChangeDetector speakerChange;

    /** Number of units already cut from front */
    private int cutPrefixLength = 0;

    /** Segment start timestamp */
    private long segStart = 0;

    /** Segment end timestamp */
    private long segEnd = 0;

    /** Indicates if last chunk ended a final segment */
    private boolean wasFinalSeg = true;

    /**
     * Private constructor (Singleton).
     */
    private VoskStreamTranscriber(Context context) {
        this.context = context.getApplicationContext();
        this.sampleRate = transcriptManager.sampleRate;
        this.mainHandler = new Handler(Looper.getMainLooper());
        this.audioQueue = new ArrayBlockingQueue<>(3);
        this.running = new AtomicBoolean(false);
        try {
            //speakerChange = new SpeakerChangeDetector(context);
            speakerChange = SpeakerChangeDetector.getInstance(context);
        } catch (Exception e) {
            Log.e(TAG, "SpeakerChangeDetector initialization FAILED. Disabled.", e);
            speakerChange = null; 
        }
    }

    /**
     * Returns singleton instance.
     */
    public static VoskStreamTranscriber getInstance(Context context) {
        if (instance == null) {
            synchronized (VoskStreamTranscriber.class) {
                if (instance == null) {
                    instance = new VoskStreamTranscriber(context);
                }
            }
        }
        return instance;
    }

    /**
     * Assign listener for transcription callbacks.
     */
    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /**
     * Switch language synchronously.
     * Loads the new model, then swaps it in atomically.
     *
     * This method is intentionally NOT synchronized at the method level.
     * Holding the instance lock for the entire network download (~30 MB, up to
     * several minutes on a slow connection) would block the processLoop worker
     * thread from delivering any subtitles while we wait.  Instead we keep the
     * lock only for the fast atomic swap at the end (Phase 3).
     *
     * Failure contract: if any phase before stop() fails we return immediately
     * without touching the running pipeline — the old language keeps working.
     */
    private void switchLanguage(String langCode, long generation) {
        Model newModel = null;
        Recognizer newRecognizer = null;
        try {
            synchronized (this) {
                if (destroyed || !switchGate.isCurrent(generation)) return;
            }
            File modelDir = LanguageModelManager.getInstance(context).loadModel(langCode);
            if (modelDir == null || !modelDir.isDirectory()) {
                throw new IllegalStateException("Model unavailable for " + langCode);
            }
            synchronized (this) {
                if (destroyed || !switchGate.isCurrent(generation)) return;
            }
            // Prepare both native objects before touching the active recognizer.
            newModel = new Model(modelDir.getAbsolutePath());
            newRecognizer = new Recognizer(newModel, sampleRate);
            synchronized (this) {
                if (destroyed || !switchGate.isCurrent(generation)) return;

                stopWorkerLocked();
                model = newModel;
                recognizer = newRecognizer;
                newModel = null;
                newRecognizer = null;
                currentLang = langCode;
                modelPath = modelDir.getAbsolutePath();
                specialLanguageNotSpacedOut = NOSPACE_LANGS.contains(langCode);
                lastSourceSentence = "";
                lastResetTime = lastWordDetectedTime = System.currentTimeMillis();
                lastResetWasFull = true;
                cutPrefixLength = 0;
                segStart = 0L;
                segEnd = StreamAudioCapturer.chunkSizeMs;
                wasFinalSeg = true;
                start();
                notifyLangChange(currentLang, modelPath);
                Log.i(TAG, "Loaded model for language=" + langCode);
            }
        } catch (Exception e) {
            Log.e(TAG, "Language model switch failed: " + langCode, e);
            notifySwitchFailure(langCode, generation, e);
        } finally {
            if (newRecognizer != null) {
                try { newRecognizer.close(); } catch (Exception e) { Log.w(TAG, "Closing unused recognizer", e); }
            }
            if (newModel != null) {
                try { newModel.close(); } catch (Exception e) { Log.w(TAG, "Closing unused model", e); }
            }
            synchronized (this) {
                switchGate.complete(generation);
            }
        }
    }

    /** Invalidate an unwanted download without destroying a currently active recognizer. */
    public synchronized void cancelPendingSwitch() {
        switchGate.cancel();
    }

    /** Ignore duplicate pending requests; only a genuinely different language supersedes one. */
    public synchronized void switchLanguageAsync(String langCode) {
        if (destroyed) return;
        final long generation = switchGate.request(langCode, currentLang);
        if (generation == LanguageSwitchGate.IGNORE) return;
        if (switchExecutor == null || switchExecutor.isShutdown()) {
            switchExecutor = Executors.newSingleThreadExecutor();
        }
        try {
            switchExecutor.submit(() -> switchLanguage(langCode, generation));
        } catch (RuntimeException e) {
            switchGate.complete(generation);
            notifySwitchFailure(langCode, generation, e);
        }
    }

    /**
     * Starts worker thread.
     */
    private synchronized void start() {
        if (model == null) {
            Log.i(TAG, "Cannot start: Model was null for lang - " + currentLang);
            return;
        }
        if (recognizer == null) {
            Log.w(TAG, "Cannot start: recognizer not initialized");
            return;
        }
        if (running.getAndSet(true)) {
            return;
        }
        workerThread = new Thread(this::processLoop, "VoskWorker");
        workerThread.start();
    }

    /**
     * Enqueue audio chunk for transcription.
     */
    public void acceptAudio(TaggedAudioChunk chunk) {
        synchronized (this) {
            if (!running.get() || recognizer == null || destroyed) {
                if (chunk.getDiagnostics() != null) chunk.getDiagnostics().unavailable(chunk.getShortAudio().length);
                return;
            }

            // Speaker-change ONNX inference is intentionally disabled in the real-time audio path.
            // It performs a synchronous 1-second model inference every 250 ms and can block audio delivery.
            // Audio is kept flowing directly into the Vosk queue for low-latency transcription.
            if (!audioQueue.offer(chunk)) {
                TaggedAudioChunk discarded = audioQueue.poll();
                if (discarded != null && discarded.getDiagnostics() != null) {
                    discarded.getDiagnostics().queueDrop(discarded.getShortAudio().length);
                }
                if (!audioQueue.offer(chunk) && chunk.getDiagnostics() != null) {
                    chunk.getDiagnostics().queueDrop(chunk.getShortAudio().length);
                }
            }
        }
    }


    /**
     * Stops transcription and releases resources.
     */
    public synchronized void stop() {
        switchGate.cancel();
        stopWorkerLocked();
    }

    /** Must hold this monitor. Old workers are invalidated before native resources are closed. */
    private void stopWorkerLocked() {
        running.set(false);
        audioQueue.clear();
        Thread oldWorker = workerThread;
        workerThread = null;
        if (oldWorker != null) oldWorker.interrupt();
        if (speakerChange != null) {
            try { speakerChange.reset(true); } catch (Exception e) { Log.w(TAG, "Speaker reset failed", e); }
        }
        lastNotified = "";
        lastNotifiedUnModify = "";
        transcriptSubtitles.setLength(0);
        if (recognizer != null) {
            try {
                synchronized (lock) {
                    recognizer.close();
                }
            } catch (Exception e) {
                Log.e(TAG, "failed to close recognizer", e);
            }
            recognizer = null;
        }
        if (model != null) {
            try {
                model.close();
            } catch (Exception e) {
                Log.e(TAG, "failed to close model", e);
            }
            model = null;
            modelPath = "";
        }
        currentLang = "";
    }
    /**
     * Resets recognizer state.
     *
     * @param fullReset if true → recreate recognizer
     */
    private synchronized void resetTranscriber(boolean fullReset) {
        if (model == null) {
            Log.w(TAG, "resetTranscriber called but model not initialized");
            return;
        }
        Log.w(TAG, "reset Transcriber called and running...");
        if (recognizer != null && !fullReset) {
            try {
                synchronized (lock) {
                    recognizer.reset();
                    lastResetWasFull = false;
                }
            } catch (Exception e) {
                Log.e(TAG, "Error closing recognizer during reset", e);
            }
        } else {
            try {
                Recognizer oldRecognizer = recognizer;
                synchronized (lock) {
                    recognizer = null;
                    if (oldRecognizer != null) {
                        oldRecognizer.close();
                    }
                    recognizer = new Recognizer(model, sampleRate);
                }
                lastResetWasFull = true;
                lastSourceSentence = "";
                Log.i(TAG, "Recognizer (re)initialized successfully");
            } catch (Exception e) {
                Log.e(TAG, "Failed to create Recognizer during reset", e);
                notifyError(e);
                return;
            }
        }

        if(listener!=null && !lastNotifiedUnModify.isEmpty()) {
            segStart = Math.max(segStart-((segEnd-segStart)/countUnits(lastNotifiedUnModify)), 0);
            listener.onFinalResult(new transcriptSegment(segStart, segEnd, lastNotifiedUnModify));
        }
        lastResetTime = System.currentTimeMillis();
        cutPrefixLength = 0;
        lastNotified = "";
        lastNotifiedUnModify = "";
        transcriptSubtitles.setLength(0);
        segStart = 0L;
        segEnd = segStart + StreamAudioCapturer.chunkSizeMs;
        wasFinalSeg = true;
        // Note: lastWordDetectedTime you’ll update when words arrive.
    }
    /**
     * Main recognition loop.
     */
    private void processLoop() {
        long update_current_text_length = System.currentTimeMillis();
        try {
            while (isCurrentWorker()) {
                long now = System.currentTimeMillis();
                if (lastWordDetectedTime > lastResetTime && now - lastWordDetectedTime >= MAX_SILENCE_MS) {
                    synchronized (this) {
                        if (!isCurrentWorker()) break;
                        lastSourceSentence = "";
                        resetTranscriber(false);
                        Log.i(TAG, "Auto-reset after 3s of no new words and we detected word after the last reset");
                    }
                }

                else if (!lastResetWasFull && now - lastWordDetectedTime >= MAX_SILENCE_MS * 2) {
                    synchronized (this) {
                        if (!isCurrentWorker()) break;
                        resetTranscriber(true);
                        Log.i(TAG, "Reset after 6s of no new words and last reset wasnt full");
                    }
                }

                else if (now - lastResetTime >= MAX_RESET_INTERVAL) {
                    synchronized (this) {
                        if (!isCurrentWorker()) break;
                        resetTranscriber(true);
                        Log.i(TAG, "Auto-reset after long run");
                    }
                }

                TaggedAudioChunk chunk;
                try {
                    chunk = audioQueue.take();
                } catch (InterruptedException e) {
                    Log.i(TAG, "Transcription thread interrupted — stopping normally.");
                    break;
                } catch (Exception e) {
                    Log.e(TAG, "Error in transcription loop", e);
                    synchronized (this) {
                        if (isCurrentWorker()) { running.set(false); notifyError(e); }
                    }
                    break;
                }

                long captureToDequeueMs = CaptionDiagnostics.elapsedMs(chunk.getCapturedNanos());

                synchronized (this) {
                    if (!isCurrentWorker()) break;
                    if (lastResetTime<lastWordDetectedTime&&update_current_text_length<lastWordDetectedTime&&((chunk.getResetBefore() && !lastNotified.isEmpty() && countUnits(lastNotified)>cutPrefixLength+1) || countUnits(lastNotified)>(MainPipeline.MAX_SUBTITLES_WORDS-1))) {
                        Log.i(TAG, "====================================================================================================");
                        Log.i(TAG, "==================== 🔊 SPEAKER CHANGE DETECTED → Resetting recognizer ====================");
                        Log.i(TAG, "====================================================================================================");
                        Log.i(TAG, "==================== lastNotified: " + lastNotified + " ====================");
    
                        if(!lastSourceSentence.equals(lastNotified)) {
                            lastSourceSentence = joinTexts(lastSourceSentence, lastNotified);
                        }
                        // 2) count the words in lastNotified
                        int count = countUnits(lastNotified);
                        cutPrefixLength += count;
                        update_current_text_length = System.currentTimeMillis();
                        Log.i(TAG, "==================== lastSourceSentence: " + lastSourceSentence + " ====================");
                        Log.i(TAG, "==================== cutPrefixLength: " + cutPrefixLength + " ====================");
                        Log.i(TAG, "====================================================================================================");
                    }

                }

                String result = "";
                boolean isFinal = false;
                long recognitionStart = System.nanoTime();
                synchronized (lock) {
                    if (!isCurrentWorker()) break;
                    if (recognizer == null) {
                        if (chunk.getDiagnostics() != null) chunk.getDiagnostics().unavailable(chunk.getShortAudio().length);
                        continue;
                    }
                    isFinal = recognizer.acceptWaveForm(chunk.getShortAudio(), chunk.getShortAudio().length);
                    result = isFinal ? recognizer.getResult() : recognizer.getPartialResult();
                }
                if (chunk.getDiagnostics() != null) {
                    chunk.getDiagnostics().recognized(captureToDequeueMs, CaptionDiagnostics.elapsedMs(recognitionStart));
                }
                synchronized (this) {
                    if (!isCurrentWorker() || destroyed) break;
                    handleTexts(result, isFinal, chunk.getTime());
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Transcription thread error", e);
            synchronized (this) {
                if (isCurrentWorker()) { running.set(false); notifyError(e); }
            }
        }
    }

    private boolean isCurrentWorker() {
        return running.get() && Thread.currentThread() == workerThread && !Thread.currentThread().isInterrupted();
    }
    /**
     * Parses Vosk JSON and updates subtitles.
     */
    private boolean handleTexts(String json, boolean finalText, long chunkTime) {
        try {
            synchronized (this) {
                JSONObject obj = new JSONObject(json);
                //JSONArray wordsArr = obj.optJSONArray("result");
                List<String> newWords = new ArrayList<>();
                if (finalText) {
                    //Log.i(TAG, "🔚 FINAL JSON: " + json);
                    JSONArray wordsArr = obj.optJSONArray("result");
                    if (wordsArr != null) {
                        for (int i = 0; i < wordsArr.length(); i++) {
                            JSONObject w = wordsArr.getJSONObject(i);
                            newWords.add(w.getString("word"));
                        }
                    } else {
                        String fallback = obj.optString("text", "").trim();
                        //Log.w(TAG, "⚠️ Vosk final result has no words array. Fallback text=" + fallback);
                        if (!fallback.isEmpty()) {
                            if (specialLanguageNotSpacedOut) {
                                newWords.add(fallback);
                            } else {
                                newWords.addAll(Arrays.asList(fallback.split("\\s+")));
                            }
                        }
                    }
                    segEnd = chunkTime;
                } else {
                    String partial = obj.optString("partial", "").trim();
                    if (!partial.isEmpty()) {
                        if (specialLanguageNotSpacedOut) {
                            newWords.add(partial);
                        } else {
                            // Keep the complete partial result so live captions can
                            // appear before Vosk emits a final result at a pause.
                            String[] allWords = partial.split("\\s+");
                            newWords.addAll(Arrays.asList(allWords));
                        }
                        if(wasFinalSeg) {
                            segStart = chunkTime;
                            segEnd = segStart + StreamAudioCapturer.chunkSizeMs;
                            wasFinalSeg = false;
                        } else {
                            segEnd = chunkTime;
                        }
                    }
                }

                if (newWords.isEmpty()) {
                    //Log.i(TAG, "No transcript detected (already shown or partial too short)");
                    return false;
                }

                String text = specialLanguageNotSpacedOut
                        ? String.join("", newWords)
                        : String.join(" ", newWords);

                lastNotifiedUnModify = text;
                String textRes = removeFirstNUnits(text, cutPrefixLength);

                boolean ans = true;

                if (textRes.equals(lastNotified)) {
                    //Log.w(TAG, "No transcript detected : Same as last one");
                    ans = false;
                } else {
                    lastWordDetectedTime = System.currentTimeMillis();
                    transcriptSubtitles.replace(0, transcriptSubtitles.length(), textRes);

                    notifyListener(lastSourceSentence, transcriptSubtitles.toString());
                }

                if (finalText) {
                    lastSourceSentence = text;
                    resetTranscriber(false);
                    Log.i(TAG, "💡 reset final results");
                }

                return ans;
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to handle transcript text: ", e);
            return false;
        }
    }
    /**
     * Dispatch subtitle update to UI thread.
     */
    private void notifyListener(String lastSentence, String currentText) {
        if (listener != null) {
            final Thread sourceWorker = workerThread;
            mainHandler.post(() -> {
                Listener target;
                synchronized (this) {
                    if (destroyed || !running.get() || workerThread != sourceWorker) return;
                    target = listener;
                }
                if (target != null) target.onTranscriptionUpdate(lastSentence, currentText);
            });
            lastNotified = currentText;
        }
    }

    /**
     * Notifies model change.
     */
    private void notifyLangChange(String newLang, String Path) {
        if (listener != null) {
            final Thread sourceWorker = workerThread;
            mainHandler.post(() -> {
                Listener target;
                synchronized (this) {
                    if (destroyed || !running.get() || workerThread != sourceWorker) return;
                    target = listener;
                }
                if (target != null) target.onModelChange(newLang, Path);
            });
        }
    }
    private void notifySwitchFailure(String language, long generation, Exception error) {
        mainHandler.post(() -> {
            Listener target;
            synchronized (this) {
                if (destroyed || !switchGate.isCurrent(generation)) return;
                target = listener;
            }
            if (target != null) target.onModelSwitchFailed(language, error);
        });
    }
    /**
     * Notifies error.
     */
    private void notifyError(Exception e) {
        if (listener != null) {
            final Thread sourceWorker = workerThread;
            mainHandler.post(() -> {
                Listener target;
                synchronized (this) {
                    if (destroyed || workerThread != sourceWorker) return;
                    target = listener;
                }
                if (target != null) target.onError(e);
            });
        }
    }
    /**
     * Releases everything.
     */
    public synchronized void destroy() {
        destroyed = true;
        stop();
        if (speakerChange != null) {
            speakerChange.close();
        }
        switchExecutor.shutdownNow();
        synchronized (VoskStreamTranscriber.class) {
            if (instance == this) {
                instance = null;
            }
        }
    }

    /**
     * Returns true if currently building a sentence.
     */
    public boolean inTheMiddle() {
        return !lastNotifiedUnModify.isEmpty();
    }

    private String joinTexts(String a, String b) {
        if (a == null) a = "";
        if (b == null) b = "";
        if (a.isEmpty()) return b.stripLeading();
        if (b.isEmpty()) return a.stripTrailing();

        Locale locale = Locale.forLanguageTag(currentLang);
        boolean noSpaceLang = NOSPACE_LANGS.contains(locale.getLanguage());

        if (noSpaceLang) {
            return a + b;
        } else {
            boolean needsSpace = !a.endsWith(" ") && !b.startsWith(" ");
            return needsSpace ? a + " " + b : a + b;
        }
    }

    private int countUnits(String text) {
        Locale locale = Locale.forLanguageTag(currentLang);
        boolean noSpace = NOSPACE_LANGS.contains(locale.getLanguage());

        BreakIterator bi = noSpace
                ? BreakIterator.getCharacterInstance(locale)
                : BreakIterator.getWordInstance(locale);
        bi.setText(text);

        int count = 0;
        int start = bi.first();
        for (int end = bi.next(); end != BreakIterator.DONE; start = end, end = bi.next()) {
            String piece = text.substring(start, end);
            if (noSpace) {
                count++;
            } else {
                int cp = piece.codePointAt(0);
                if (Character.isLetterOrDigit(cp)) {
                    count++;
                }
            }
        }
        return count;
    }

    private String removeFirstNUnits(String text, int unitsToRemove) {
        if (text == null || text.isEmpty() || unitsToRemove <= 0) return text;

        Locale locale = Locale.forLanguageTag(currentLang);
        boolean noSpaceLang = NOSPACE_LANGS.contains(locale.getLanguage());

        BreakIterator bi = noSpaceLang
                ? BreakIterator.getCharacterInstance(locale)
                : BreakIterator.getWordInstance(locale);

        bi.setText(text);
        int start = bi.first();
        int count = 0;

        for (int end = bi.next(); end != BreakIterator.DONE; start = end, end = bi.next()) {
            if (noSpaceLang) {
                count++;
            } else {
                String piece = text.substring(start, end);
                int cp = piece.codePointAt(0);
                if (Character.isLetterOrDigit(cp)) {
                    count++;
                } else {
                    continue;
                }
            }
            if (count >= unitsToRemove) {
                return text.substring(end).stripLeading();
            }
        }

        return "";
    }



    /**
     * Listener for transcription events.
     */
    public interface Listener {

        /** Called when partial subtitles update */
        void onTranscriptionUpdate(String lastSentence, String fullText);

        /** Called when a final segment is produced */
        void onFinalResult(transcriptSegment seg);

        /** Called on fatal error */
        void onError(Exception e);

        /** Called after language model change */
        void onModelChange(String newLang, String modelPath);

        void onModelSwitchFailed(String language, Exception error);
    }
}
