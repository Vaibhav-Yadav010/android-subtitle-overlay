package com.example.subtitles.view_model;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.annotation.RequiresApi;

import com.example.subtitles.model.transcription.correction.transcriptSegment;
import com.example.subtitles.model.translation.MlKitTranslator;
import com.example.subtitles.util.CaptionDiagnostics;
import com.example.subtitles.view.overlay.SubtitleOverlayService;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.BreakIterator;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainPipeline {
    public static final int MAX_SUBTITLES_WORDS = 10;
    private static final String TAG = "MainPipeline";
    private static final long TRANSLATION_RETRY_DELAY_MS = 500L;
    private static final int MAX_TRANSLATION_RETRIES = 120;
    private final transcriptManager transcriber;
    private final MlKitTranslator translator;
    private final StringBuilder transcript = new StringBuilder();
    private final Context cxt;
    private final AtomicBoolean started = new AtomicBoolean(false);
    private final AtomicBoolean destroyed = new AtomicBoolean(false);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private volatile Listener listener;
    private JSONObject googleLangMap;
    private String sourceLang = "auto";
    private String srcLang = "en";
    private String subtitleLang = "en";
    private boolean subtitlesServiceReady = false;
    private boolean translatorNeedsResume = false;
    private CaptionDiagnostics.Session diagnostics;

    private String pendingTranslationSentence = "";
    private String pendingTranslationText = "";
    private String pendingTranslationRaw = "";
    private int translationRetryCount = 0;

    private final Runnable translationRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!started.get() || translator == null || pendingTranslationText.isEmpty()) return;
            if (translator.isReady()) {
                translatePendingText();
            } else if (translationRetryCount < MAX_TRANSLATION_RETRIES) {
                translationRetryCount++;
                handler.postDelayed(this, TRANSLATION_RETRY_DELAY_MS);
            } else {
                translationRetryCount = 0;
                showOverlayStatus("Translation model is still loading…");
            }
        }
    };

    private final Runnable resetRunnable = () -> {
        Log.d(TAG, "Resetting subtitles due to timeout");
        if (listener != null) {
            listener.onTranscriptionUpdate("");
            listener.onTransltionUpdate("");
        }
        if (subtitlesServiceReady) {
            SubtitleOverlayService.updateText("");
        }
    };

    public MainPipeline(Context context) throws IOException {
        this.cxt = context.getApplicationContext();
        MlKitTranslator tempTransltor = null;
        try {
            tempTransltor = new MlKitTranslator(this.cxt, srcLang, subtitleLang);
        } catch (Exception e) {
            Log.e(TAG, "Translator initialization failed", e);
            notifyError(e.getMessage());
        }
        translator = tempTransltor;

        try (InputStream is = this.cxt.getAssets().open("google_dict.json")) {
            int size = is.available();
            byte[] buffer = new byte[size];
            is.read(buffer);
            String json = new String(buffer, StandardCharsets.UTF_8);
            googleLangMap = new JSONObject(json);
            Log.d(TAG, "Google language map loaded with " + googleLangMap.length() + " entries");
        } catch (IOException | JSONException e) {
            Log.e(TAG, "Failed to load google_dict.json", e);
            googleLangMap = new JSONObject();
        }

        this.transcriber = transcriptManager.getInstance(this.cxt, srcLang, googleLangMap);
        this.transcriber.setListener(new transcriptManager.Listener() {
            @Override
            public void onTranscriptionUpdate(String lastSourceSentence, String fullText) {
                handler.removeCallbacks(resetRunnable);
                transcript.setLength(0);
                transcript.append(fullText);
                if (started.get() && diagnostics != null && !fullText.isEmpty()) diagnostics.transcript(fullText);

                if (listener != null) {
                    listener.onTranscriptionUpdate(lastSourceSentence + "\n|||||||\n" + fullText);
                }

                if (fullText.isEmpty()) {
                    pendingTranslationSentence = "";
                    pendingTranslationText = "";
                    pendingTranslationRaw = "";
                    if (subtitlesServiceReady) SubtitleOverlayService.updateText("");
                } else if (translator != null && !srcLang.equals(subtitleLang)) {
                    String rawDisplayText = trimToLastNUnits(fullText, srcLang, MAX_SUBTITLES_WORDS);
                    pendingTranslationSentence = lastSourceSentence;
                    pendingTranslationText = fullText;
                    pendingTranslationRaw = rawDisplayText;
                    translationRetryCount = 0;
                    handler.removeCallbacks(translationRetryRunnable);
                    if (translator.isReady()) {
                        translatePendingText();
                    } else {
                        // Do not pretend untranslated source text is a translation.
                        showOverlayStatus("Preparing translation…");
                        if (listener != null) listener.onTransltionUpdate("Loading translation…");
                        handler.postDelayed(translationRetryRunnable, TRANSLATION_RETRY_DELAY_MS);
                    }
                } else {
                    String rawDisplayText = trimToLastNUnits(fullText, srcLang, MAX_SUBTITLES_WORDS);
                    if (!rawDisplayText.isEmpty() && subtitlesServiceReady) {
                        SubtitleOverlayService.updateText(rawDisplayText);
                    }
                    if (listener != null) listener.onTransltionUpdate("No translation needed");
                }
                handler.postDelayed(resetRunnable, 2000);
            }

            @Override
            public void onFinalResult(transcriptSegment seg) {
            }

            @Override
            public void onError(Exception e) {
                notifyError(e == null ? "Unknown transcription error" : e.getMessage());
            }

            @Override
            public void onModelTranscriptChange(String newLang) {
                if (!newLang.isEmpty() && !newLang.equals(srcLang)) {
                    srcLang = newLang;
                    Log.i(TAG, "Vosk source language changed to " + newLang);
                    showOverlayStatus("Preparing translation…");
                    if (!setLanguage(subtitleLang)) {
                        notifyError("Unable to initialize translation for source language: " + newLang);
                    }
                }
            }

            @Override
            public void onLanguageDetected(String lang) {
                if (listener != null) {
                    listener.onLanguageDetected("Language: " + lang + " : " + lang + "(X)");
                }

                // IMPORTANT: Silero detects the language before Vosk finishes
                // downloading/loading the new Vosk model. Start the ML Kit model
                // download immediately so the two slow operations overlap.
                if (started.get() && "auto".equals(sourceLang) && lang != null && !lang.isEmpty()) {
                    String detectedLang = mapGoogleLanguage(lang);
                    if (!detectedLang.isEmpty() && !detectedLang.equals(srcLang)) {
                        srcLang = detectedLang;
                        if (!srcLang.equals(subtitleLang) && translator != null) {
                            showOverlayStatus("Preparing translation…");
                            if (!setLanguage(subtitleLang)) {
                                notifyError("Unable to initialize translation " + srcLang + " -> " + subtitleLang);
                            }
                        }
                    }
                }
            }

            @Override
            public void onLanguageChange(String lang) {
                if (listener != null) listener.onLanguageDetected("Language: " + lang + " : " + lang + "(V)");
            }
        });
    }

    private String mapGoogleLanguage(String lang) {
        if (lang == null || lang.trim().isEmpty()) return "";
        String normalized = lang.trim();
        if (googleLangMap != null && googleLangMap.has(normalized)) {
            String mapped = googleLangMap.optString(normalized, normalized);
            if (mapped != null && !mapped.trim().isEmpty()) return mapped.trim();
        }
        return normalized;
    }

    private void showOverlayStatus(String status) {
        if (subtitlesServiceReady && started.get()) {
            SubtitleOverlayService.updateText(status);
        }
    }

    private void translatePendingText() {
        if (!started.get() || translator == null || pendingTranslationText.isEmpty() || !translator.isReady()) return;

        final String lastSourceSentence = pendingTranslationSentence;
        final String fullText = pendingTranslationText;
        final String rawDisplayText = pendingTranslationRaw;
        pendingTranslationSentence = "";
        pendingTranslationText = "";
        pendingTranslationRaw = "";
        handler.removeCallbacks(translationRetryRunnable);
        translationRetryCount = 0;

        final String translationInput = lastSourceSentence == null || lastSourceSentence.trim().isEmpty()
                ? fullText.trim()
                : lastSourceSentence.trim() + "\n" + fullText.trim();

        try {
            translator.translate("", translationInput, new MlKitTranslator.TranslationCallback() {
                @Override
                public void onResult(String fullTranslated, String translated) {
                    if (!started.get()) return;
                    String displayText = translated == null || translated.isEmpty()
                            ? rawDisplayText
                            : trimToLastNUnits(translated, subtitleLang, MAX_SUBTITLES_WORDS);
                    if (!displayText.isEmpty() && subtitlesServiceReady) {
                        SubtitleOverlayService.updateText(displayText);
                    }
                    Log.d(TAG, "Translation result received; display='" + displayText + "'");
                    if (listener != null) listener.onTransltionUpdate(fullTranslated);
                }

                @Override
                public void onError(MlKitTranslator.TranslationException e) {
                    if (!started.get()) return;
                    Log.e(TAG, "Translation error", e);
                    showOverlayStatus("Translation unavailable — retrying…");
                    if (listener != null) listener.onTransltionUpdate("Translation failed; retrying");
                }
            });
        } catch (Exception e) {
            Log.e(TAG, "Translator translate failed", e);
            showOverlayStatus("Translation unavailable — retrying…");
        }
    }

    private String trimToLastNUnits(String text, String langTag, int maxUnits) {
        if (text == null || text.isEmpty() || maxUnits <= 0) return "";
        Locale locale = Locale.forLanguageTag(langTag);
        BreakIterator bi = BreakIterator.getWordInstance(locale);
        bi.setText(text);
        List<Integer> boundaries = new ArrayList<>();
        int start = bi.first();
        for (int end = bi.next(); end != BreakIterator.DONE; start = end, end = bi.next()) {
            String piece = text.substring(start, end);
            if (!piece.isEmpty() && Character.isLetterOrDigit(piece.codePointAt(0))) boundaries.add(start);
        }
        boundaries.add(text.length());
        int total = boundaries.size() - 1;
        if (total <= maxUnits) return text;
        int cutIndex = boundaries.get(total - maxUnits);
        return text.substring(cutIndex).trim();
    }

    public boolean setParmeters() {
        if (!started.get()) {
            Log.i(TAG, "pipeline not working (running) yet there is no need to do it now...");
            return false;
        }
        SharedPreferences prefs = cxt.getSharedPreferences("subrima_prefs", Context.MODE_PRIVATE);
        String selectedSource = prefs.getString("pref_source_lang", "auto");
        String selectedTarget = prefs.getString("pref_subtitle_lang", "en");

        boolean sourceChanged = false;
        if (!"auto".equals(selectedSource) && !selectedSource.equals(srcLang)) {
            srcLang = selectedSource;
            sourceChanged = true;
        }
        sourceLang = selectedSource;
        boolean targetChanged = !subtitleLang.equals(selectedTarget);

        boolean translatorReconfigured = false;
        if ((sourceChanged || targetChanged) && translator != null) {
            translatorReconfigured = setLanguage(selectedTarget);
            if (!translatorReconfigured) {
                notifyError("Unable to initialize translation " + srcLang + " -> " + selectedTarget);
            }
        }
        if (translatorReconfigured) translatorNeedsResume = false;

        transcriber.setParmeters();
        return translatorReconfigured;
    }

    public void setListener(Listener l) {
        this.listener = l;
    }

    @RequiresApi(api = Build.VERSION_CODES.Q)
    public synchronized boolean start() {
        if (destroyed.get()) {
            Log.w(TAG, "Cannot start destroyed pipeline");
            return false;
        }
        if (started.get()) {
            Log.i(TAG, "Already translating");
            return false;
        }
        started.set(true);
        diagnostics = CaptionDiagnostics.begin();
        boolean translatorReconfigured = false;
        try {
            translatorReconfigured = setParmeters();
            boolean transcriberStarted = transcriber.start();
            if (!transcriberStarted) {
                started.set(false);
                diagnostics.finish();
                Log.w(TAG, "Audio/transcription pipeline failed to start");
                return false;
            }

            if (translator != null && translatorNeedsResume && !translatorReconfigured) {
                translator.resume(new MlKitTranslator.ReadyListener() {
                    @Override public void onReady() {
                        Log.i(TAG, "Translator models are ready after resume");
                        translatePendingText();
                    }
                    @Override public void onError(Exception e) {
                        Log.e(TAG, "Translator failed to resume", e);
                        notifyError(e.getMessage());
                    }
                });
                translatorNeedsResume = false;
            }

            Intent overlayIntent = new Intent(cxt, SubtitleOverlayService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) cxt.startForegroundService(overlayIntent);
            else cxt.startService(overlayIntent);
            subtitlesServiceReady = true;
            SubtitleOverlayService.showOverlay();

            if (!srcLang.equals(subtitleLang) || "auto".equals(sourceLang)) {
                showOverlayStatus("auto".equals(sourceLang) ? "Detecting language…" : "Preparing translation…");
            }
            return true;
        } catch (Exception e) {
            Log.e(TAG, "Pipeline start failed", e);
            try { transcriber.stop(); } catch (Exception cleanupError) { Log.w(TAG, "Failed to clean up transcriber after start failure", cleanupError); }
            started.set(false);
            diagnostics.finish();
            subtitlesServiceReady = false;
            handler.removeCallbacks(resetRunnable);
            handler.removeCallbacks(translationRetryRunnable);
            return false;
        }
    }

    public synchronized void stop() {
        if (!started.get()) return;
        handler.removeCallbacks(resetRunnable);
        handler.removeCallbacks(translationRetryRunnable);
        pendingTranslationSentence = "";
        pendingTranslationText = "";
        pendingTranslationRaw = "";
        translationRetryCount = 0;
        SubtitleOverlayService.hideOverlay();
        subtitlesServiceReady = false;
        transcriber.stop();
        if (translator != null) translator.pause();
        translatorNeedsResume = true;
        if (srcLang.isEmpty()) srcLang = "en";
        started.set(false);
        if (diagnostics != null) diagnostics.finish();
    }

    public synchronized void destroy() {
        if (!destroyed.compareAndSet(false, true)) return;
        stop();
        cxt.stopService(new Intent(cxt, SubtitleOverlayService.class));
        transcriber.close();
        if (translator != null) {
            try { translator.close(); } catch (Exception e) { Log.w(TAG, "Error closing Translator", e); }
        }
        listener = null;
        Log.i(TAG, "Pipeline destroyed");
    }

    private void notifyError(String e) {
        Listener currentListener = listener;
        if (currentListener != null) currentListener.onError(e);
    }

    public boolean setLanguage(String newDstLang) {
        try {
            if (translator != null) {
                Log.d(TAG, "Requesting to switch translation language to: " + srcLang + "->" + newDstLang);
                boolean success = translator.setLanguages(srcLang, newDstLang);
                if (success) {
                    subtitleLang = newDstLang;
                    Log.i(TAG, "Successfully switched target language to: " + newDstLang);
                } else {
                    Log.w(TAG, "Failed to switch target language to: " + newDstLang);
                }
                return success;
            }
            Log.w(TAG, "Translator instance is null – cannot switch language");
            return false;
        } catch (Exception e) {
            Log.e(TAG, "Exception while switching target language", e);
            return false;
        }
    }

    public interface Listener {
        void onLanguageDetected(String lang);
        void onTranscriptionUpdate(String fullText);
        void onTransltionUpdate(String translate);
        void onError(String e);
    }
}
