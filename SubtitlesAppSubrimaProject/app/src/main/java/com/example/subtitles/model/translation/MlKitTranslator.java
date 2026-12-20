package com.example.subtitles.model.translation;

import com.example.subtitles.util.CaptionDiagnostics;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;

import com.google.mlkit.nl.translate.TranslateLanguage;
import com.google.mlkit.nl.translate.Translation;
import com.google.mlkit.nl.translate.Translator;
import com.google.mlkit.nl.translate.TranslatorOptions;

import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * ================================================================
 * MlKitTranslator
 * ================================================================
 *
 * Provides robust translation services using Google ML Kit's on-device
 * translation API. Supports:
 *  • Direct source->target translation
 *  • Fallback via English when direct translation fails
 *  • Thread-safe, cancelable translation requests
 *  • Sentence- and word-level extraction for incremental updates
 *
 * This class is AutoCloseable; call close() to release resources.
 */
public class MlKitTranslator implements AutoCloseable {
    private static final String TAG = "MlKitTranslator";
    // ================================================================
    // Core state
    // ================================================================
    private final Context ctx;                     // Application context
    private final ReentrantLock lock = new ReentrantLock(); // Thread safety

    private Translator directTranslator;           // Direct translation: source -> target
    private volatile boolean directReady = false;  // Ready flag for direct translator

    private Translator interTranslator;            // Intermediate translation: source -> English
    private volatile boolean interReady = false;   // Ready flag for intermediate translator

    private volatile boolean finalReady = false;   // Readiness for English->target step
    private volatile boolean useIntermediate = false; // Flag indicating fallback via English

    private String sourceLang;                     // Current source language
    private String targetLang;                     // Current target language

    private final AtomicInteger requestCounter = new AtomicInteger(0); // Tracks latest request ID
    private final AtomicInteger modelGeneration = new AtomicInteger(0); // Tracks latest model initialization

    // Keep only the newest transcription update while one ML Kit request is running.
    private final Object translationQueueLock = new Object();
    private PendingTranslation activeTranslation;
    private PendingTranslation pendingTranslation;

    private static final class PendingTranslation {
        final String lastSourceSentence;
        final String text;
        final TranslationCallback callback;
        final CaptionDiagnostics.Session diagnostics;
        final long submittedNanos;

        PendingTranslation(String lastSourceSentence, String text, TranslationCallback callback) {
            this.lastSourceSentence = lastSourceSentence;
            this.text = text;
            this.callback = callback;
            diagnostics = CaptionDiagnostics.current();
            submittedNanos = System.nanoTime();
            if (diagnostics != null) diagnostics.translationSubmitted();
        }

        void onResult(String full, String translated) {
            if (diagnostics != null) diagnostics.translated(CaptionDiagnostics.elapsedMs(submittedNanos), text, translated);
            callback.onResult(full, translated);
        }

        void onError(TranslationException e) {
            if (diagnostics != null) diagnostics.translationFailed(CaptionDiagnostics.elapsedMs(submittedNanos));
            callback.onError(e);
        }
    }

    // ================================================================
    // Listener for model readiness
    // ================================================================
    public interface ReadyListener {
        void onReady();       // Called when model is ready for use
        void onError(Exception e); // Called on any initialization error
    }

    // ================================================================
    // Constructor
    // ================================================================
    /**
     * Initialize translator with given source and target languages.
     * Begins model download/initialization asynchronously.
     *
     * @param context    Application context
     * @param sourceLang ISO language tag for source
     * @param targetLang ISO language tag for target
     */
    public MlKitTranslator(@NonNull Context context,
                           @NonNull String sourceLang,
                           @NonNull String targetLang) {
        this.ctx = context.getApplicationContext();
        this.sourceLang = sourceLang;
        this.targetLang = targetLang;
        try {
            initModelsWithCallback();
        } catch (Exception e) {
            Log.e(TAG, "Initialization error", e);
            // Model not ready; flags remain false
        }
    }
    // ================================================================
    // Initialization helpers
    // ================================================================
    /**
     * Initialize models with default logging listener.
     */
    private void initModelsWithCallback() {
        initModelsWithCallback(new ReadyListener() {
            @Override
            public void onReady() {
                Log.d(TAG, "Translator is ready (default listener)");
            }

            @Override
            public void onError(Exception e) {
                Log.e(TAG, "Translator error (default listener)", e);
            }
        });
    }

    /**
     * Initialize translation models, with fallback logic.
     * If direct translation fails, attempts source->English->target.
     *
     * @param listener Callback when models are ready or error occurs
     */
    private void initModelsWithCallback(ReadyListener listener) {
        lock.lock();
        try {
            final int generation = modelGeneration.incrementAndGet();
            requestCounter.incrementAndGet(); // Invalidate callbacks for the previous model
            invalidateTranslationQueue();
            directReady = interReady = finalReady = false;
            useIntermediate = false;

            closeTranslators();

            final String src = safeLanguage(sourceLang);
            final String tgt = safeLanguage(targetLang);
            // Build direct translator
            directTranslator = Translation.getClient(new TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(tgt)
                    .build());
            // Attempt to download model
            directTranslator.downloadModelIfNeeded()
                    .addOnSuccessListener(v -> {
                        if (!isCurrentGeneration(generation)) return;
                        directReady = true;
                        listener.onReady();
                    })
                    .addOnFailureListener(e -> {
                        if (!isCurrentGeneration(generation)) return;
                        Log.w(TAG, "Direct model failed, attempting fallback via English", e);
                        setupIntermediate(new ReadyListener() {
                            @Override
                            public void onReady() {
                                if (isCurrentGeneration(generation)) listener.onReady();
                            }

                            @Override
                            public void onError(Exception fallbackError) {
                                if (isCurrentGeneration(generation)) {
                                    listener.onError(new TranslationException.DownloadError(e));
                                }
                            }
                        }, generation, src, tgt);
                    });

        } finally {
            lock.unlock();
        }
    }

    /**
     * Setup intermediate translation path: source->English->target.
     * Called when direct translation is not possible.
     *
     * @param listener Callback for readiness or errors
     */
    private void setupIntermediate(ReadyListener listener, int generation,
                                   String src, String tgt) {
        lock.lock();
        try {
            if (!isCurrentGeneration(generation)) return;

            String eng = TranslateLanguage.ENGLISH;
            TranslatorOptions interOpts = new TranslatorOptions.Builder()
                    .setSourceLanguage(src)
                    .setTargetLanguage(eng)
                    .build();
            interTranslator = Translation.getClient(interOpts);

            interTranslator.downloadModelIfNeeded()
                    .addOnSuccessListener(v -> {
                        if (!isCurrentGeneration(generation)) return;
                        interReady = true;
                        useIntermediate = true;
                        // Prepare English->target final step if needed
                        if (!eng.equals(tgt)) {
                            TranslatorOptions finalOpts = new TranslatorOptions.Builder()
                                    .setSourceLanguage(eng)
                                    .setTargetLanguage(tgt)
                                    .build();
                            lock.lock();
                            try {
                                if (!isCurrentGeneration(generation)) return;
                                directTranslator = Translation.getClient(finalOpts);
                            } finally {
                                lock.unlock();
                            }

                            final Translator finalTranslator = directTranslator;
                            finalTranslator.downloadModelIfNeeded()
                                    .addOnSuccessListener(v2 -> {
                                        if (!isCurrentGeneration(generation)) return;
                                        finalReady = true;
                                        listener.onReady();
                                    })
                                    .addOnFailureListener(e -> {
                                        if (!isCurrentGeneration(generation)) return;
                                        Log.e(TAG, "Final fallback model (en->target) failed", e);
                                        listener.onError(new TranslationException.NoTranslationPath());
                                    });

                        } else {
                            if (!isCurrentGeneration(generation)) return;
                            finalReady = true;
                            listener.onReady();
                        }
                    })
                    .addOnFailureListener(e2 -> {
                        if (!isCurrentGeneration(generation)) return;
                        Log.e(TAG, "Intermediate model (source->en) failed", e2);
                        listener.onError(new TranslationException.NoTranslationPath());
                    });

        } finally {
            lock.unlock();
        }
    }

    private boolean isCurrentGeneration(int generation) {
        return modelGeneration.get() == generation;
    }

    // ================================================================
    // Language safety & getters
    // ================================================================
    /**
     * Validate language tag, fallback to English if invalid.
     */
    private String safeLanguage(@NonNull String tag) {
        try {
            return TranslateLanguage.fromLanguageTag(tag);
        } catch (IllegalArgumentException e) {
            Log.e(TAG, "Invalid language tag: " + tag + ", falling back to English", e);
            return TranslateLanguage.ENGLISH;
        }
    }
    /**
     * Check if the translator is fully ready.
     */
    public boolean isReady() {
        if (!useIntermediate) return directReady;
        return interReady && finalReady;
    }
    /**
     * Update source/target languages, reinitializing models if needed.
     *
     * @return true if languages were changed
     */
    public boolean setLanguages(@NonNull String newSource, @NonNull String newTarget) {
        lock.lock();
        try {
            Set<String> supported = new HashSet<>(TranslateLanguage.getAllLanguages());
            if (!supported.contains(newTarget) || !supported.contains(newSource)) {
                Log.w(TAG, "Unsupported target language: " + newTarget + " || " + newSource);
                return false;
            }

            boolean someLangChange = false;
            if (!newSource.equals(sourceLang)) {
                sourceLang = newSource;
                someLangChange = true;
            }
            if (!newTarget.equals(targetLang)) {
                targetLang = newTarget;
                someLangChange = true;
            }

            if (someLangChange || (directTranslator == null && interTranslator == null)) {
                // Rebuild models for new languages
                initModelsWithCallback();
            }

            return true; // The requested pair is valid, even if it was already configured.
        } catch (Exception e) {
            Log.e(TAG, "Error setting languages", e);
            return false;
        } finally {
            lock.unlock();
        }
    }

    // ================================================================
    // Translation logic
    // ================================================================
    /**
     * Translate given text. Supports incremental updates and
     * automatic handling of fallback via English if needed.
     *
     * @param lastSourceSentence Previous source sentence (for context)
     * @param text Current text to translate
     * @param callback Callback for translation results
     */
    public void translate(String lastSourceSentence, @NonNull String text, @NonNull TranslationCallback callback) {
        synchronized (translationQueueLock) {
            if (pendingTranslation != null && pendingTranslation.diagnostics != null) {
                pendingTranslation.diagnostics.translationReplaced();
            }
            pendingTranslation = new PendingTranslation(lastSourceSentence, text, callback);
        }

        startNextTranslation();
    }

    private void startNextTranslation() {
        lock.lock();
        try {
            final PendingTranslation request;
            synchronized (translationQueueLock) {
                if (activeTranslation != null || pendingTranslation == null) return;
                request = pendingTranslation;
                pendingTranslation = null;
                activeTranslation = request;
            }
            final int myId = requestCounter.incrementAndGet();
            try {
                if (!isReady()) {
                    deliverError(request, myId, new TranslationException.NotReady());
                    return;
                }

                final String input = request.text.trim();
                if (!useIntermediate) {
                    directTranslator.translate(input)
                            .addOnSuccessListener(res -> deliverResult(request, myId, res))
                            .addOnFailureListener(e -> deliverError(request, myId, new TranslationException.ServiceError(e)))
                            .addOnCanceledListener(() -> finishTranslation(request));
                } else {
                    final Translator secondStep = directTranslator;
                    final boolean englishTarget = TranslateLanguage.ENGLISH.equals(safeLanguage(targetLang));
                    interTranslator.translate(input)
                            .addOnSuccessListener(interRes -> {
                                lock.lock();
                                try {
                                    if (requestCounter.get() != myId) {
                                        finishTranslation(request);
                                    } else if (englishTarget) {
                                        deliverResult(request, myId, interRes);
                                    } else {
                                        secondStep.translate(interRes)
                                                .addOnSuccessListener(res -> deliverResult(request, myId, res))
                                                .addOnFailureListener(e -> deliverError(request, myId, new TranslationException.ServiceError(e)))
                                                .addOnCanceledListener(() -> finishTranslation(request));
                                    }
                                } catch (Exception e) {
                                    deliverError(request, myId, new TranslationException.ServiceError(e));
                                } finally {
                                    lock.unlock();
                                }
                            })
                            .addOnFailureListener(e -> deliverError(request, myId, new TranslationException.ServiceError(e)))
                            .addOnCanceledListener(() -> finishTranslation(request));
                }
            } catch (Exception e) {
                deliverError(request, myId, new TranslationException.ServiceError(e));
            }
        } finally {
            lock.unlock();
        }
    }

    private void deliverResult(PendingTranslation request, int id, String result) {
        try {
            if (requestCounter.get() == id) request.onResult(result, result);
        } finally {
            finishTranslation(request);
        }
    }

    private void deliverError(PendingTranslation request, int id, TranslationException error) {
        try {
            if (requestCounter.get() == id) request.onError(error);
        } finally {
            finishTranslation(request);
        }
    }

    private void finishTranslation(PendingTranslation request) {
        synchronized (translationQueueLock) {
            // A callback from a closed language model cannot release a newer model's slot.
            if (activeTranslation != request) return;
            activeTranslation = null;
        }
        startNextTranslation();
    }

    private void invalidateTranslationQueue() {
        synchronized (translationQueueLock) {
            pendingTranslation = null;
            activeTranslation = null;
        }
    }

    // ================================================================
    // Text utility methods (sentence/word splitting)
    // ================================================================
    private int countSentences(String text, Locale locale) {
        BreakIterator bi = BreakIterator.getSentenceInstance(locale);
        bi.setText(text.trim());
        int count = 0, start = bi.first(), end = bi.next();
        while (end != BreakIterator.DONE) {
            if (!text.substring(start, end).trim().isEmpty()) count++;
            start = end; end = bi.next();
        }
        return count;
    }

    private int countWords(String text, Locale locale) {
        BreakIterator bi = BreakIterator.getWordInstance(locale);
        bi.setText(text.trim());
        int count = 0, start = bi.first(), end = bi.next();
        while (end != BreakIterator.DONE) {
            String word = text.substring(start, end).trim();
            if (!word.isEmpty() && Character.isLetterOrDigit(word.codePointAt(0))) {
                count++;
            }
            start = end;
            end = bi.next();
        }
        return Math.max(1, count);
    }


    private List<String> splitBySentences(String text, Locale locale) {
        BreakIterator bi = BreakIterator.getSentenceInstance(locale);
        bi.setText(text.trim());
        List<String> list = new ArrayList<>();
        int start = bi.first(), end = bi.next();
        while (end != BreakIterator.DONE) {
            String s = text.substring(start, end).trim();
            if (!s.isEmpty()) list.add(s);
            start = end; end = bi.next();
        }
        return list;
    }

    private List<String> splitByWords(String text, Locale locale) {
        BreakIterator bi = BreakIterator.getWordInstance(locale);
        bi.setText(text.trim());
        List<String> list = new ArrayList<>();
        int start = bi.first(), end = bi.next();
        while (end != BreakIterator.DONE) {
            String w = text.substring(start, end).trim();
            if (!w.isEmpty() && Character.isLetterOrDigit(w.codePointAt(0))) {
                list.add(w);
            }
            start = end;
            end = bi.next();
        }
        return list;
    }

    /**
     * Extracts the portion of translated text corresponding to new input.
     * Uses sentence or word boundaries for precision.
     */
    private String extractNewPortion(String fullTranslated,
                                     String newText,
                                     String sourceLangTag,
                                     String targetLangTag) {
        if (fullTranslated == null || fullTranslated.trim().isEmpty()) {
            Log.i(TAG, "✅ extractLastSentenceByBoundary returning: ''");
            Log.i(TAG, "🔤 FULL TRANSLATION:\n" + fullTranslated);
            Log.d(TAG, "*************************************************************************************");
            return "";
        }

        Locale srcLocale = Locale.forLanguageTag(sourceLangTag);
        Locale tgtLocale = Locale.forLanguageTag(targetLangTag);

        int sentenceCount = countSentences(newText, srcLocale);
        String subtitles = "";
        if (sentenceCount > 1) {
            List<String> sentences = splitBySentences(fullTranslated, tgtLocale);
            int from = Math.max(0, sentences.size() - sentenceCount);
            subtitles = String.join(" ", sentences.subList(from, sentences.size()));
        } else {
            int wordCount = countWords(newText, srcLocale);
            List<String> words = splitByWords(fullTranslated, tgtLocale);
            int from = Math.max(0, words.size() - wordCount);
            subtitles = String.join(" ", words.subList(from, words.size()));
        }

        Log.i(TAG, "✅ extractLastSentenceByBoundary returning: '" + subtitles + "'");
        Log.i(TAG, "🔤 FULL TRANSLATION:\n" + fullTranslated);
        Log.d(TAG, "*************************************************************************************");

        return subtitles;
    }

    // ================================================================
    // Pause/resume/close
    // ================================================================
    /** Pause translation, increment request counter and close current models */
    public void pause() {
        lock.lock();
        try {
            modelGeneration.incrementAndGet();
            requestCounter.incrementAndGet();
            invalidateTranslationQueue();
            closeTranslators();
            directReady = interReady = finalReady = false;
            Log.d(TAG, "Translator paused");
        } catch (Exception e) {
            Log.e(TAG, "Error during pause()", e);
        } finally {
            lock.unlock();
        }
    }
    /** Resume translation by reinitializing models asynchronously */
    public void resume(ReadyListener listener) {
        // ML Kit downloads asynchronously; configure on the calling lifecycle thread
        // so a deferred resume cannot override a subsequent language selection.
        try {
            initModelsWithCallback(listener);
        } catch (Exception e) {
            Log.e(TAG, "Error during resume()", e);
            listener.onError(e);
        }
    }

    /** Close translators and release resources */
    @Override
    public void close() {
        lock.lock();
        try {
            modelGeneration.incrementAndGet();
            requestCounter.incrementAndGet();
            invalidateTranslationQueue();
            closeTranslators();
        } catch (Exception e) {
            Log.e(TAG, "Error during close()", e);
        } finally {
            lock.unlock();
        }
    }
    /** Close both direct and intermediate translators */
    private void closeTranslators() {
        try {
            if (directTranslator != null) {
                directTranslator.close();
                directTranslator = null;
            }
            if (interTranslator != null) {
                interTranslator.close();
                interTranslator = null;
            }
        } catch (Exception e) {
            Log.e(TAG, "Error closing translators", e);
        }
    }

    // ================================================================
    // Translation callback interface
    // ================================================================
    public interface TranslationCallback {
        void onResult(String fullTranslated, @NonNull String translated);

        void onError(@NonNull TranslationException e);
    }

    // ================================================================
    // Custom exceptions
    // ================================================================
    public static abstract class TranslationException extends Exception {
        public TranslationException(String msg) {
            super(msg);
        }

        public static class NotReady extends TranslationException {
            public NotReady() {
                super("Models not ready");
            }
        }

        public static class ServiceError extends TranslationException {
            public ServiceError(Throwable cause) {
                super("Service error: " + cause.getMessage());
                initCause(cause);
            }
        }

        public static class NoTranslationPath extends TranslationException {
            public NoTranslationPath() {
                super("No available translation path (direct or via English)");
            }
        }

        public static class DownloadError extends TranslationException {
            public DownloadError(Throwable cause) {
                super("Model download failed: " + cause.getMessage());
                initCause(cause);
            }
        }


    }
}