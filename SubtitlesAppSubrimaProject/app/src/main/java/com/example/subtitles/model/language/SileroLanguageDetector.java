package com.example.subtitles.model.language;

import android.content.Context;
import android.util.Log;

import com.example.subtitles.util.AssetUtils;
import com.example.subtitles.util.CaptionDiagnostics;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;
import ai.onnxruntime.OrtSession.Result;

/**
 * Language Identification (LID) engine based on Silero ONNX model.
 *
 * <p>
 * Responsibilities:
 * <ul>
 *     <li>Load Silero language classifier model</li>
 *     <li>Maintain sliding audio window using circular buffer</li>
 *     <li>Run ONNX inference periodically</li>
 *     <li>Stabilize predictions using candidate confirmation logic</li>
 * </ul>
 *
 * <p>
 * Detection strategy:
 * <ul>
 *     <li>10-second window</li>
 *     <li>Stride of 4 seconds</li>
 *     <li>Language switches only after 2 consecutive identical detections</li>
 *     <li>Low-confidence predictions are ignored</li>
 * </ul>
 *
 * Thread-safe:
 * - Audio buffer operations guarded by {@code bufferLock}
 * - Candidate state guarded by the buffer lock; inference runs on a dedicated worker.
 */
public class SileroLanguageDetector implements AutoCloseable {
    private static final String TAG = "SileroLangDetector";
    /**
     * Language dictionary asset name.
     *
     * Note: The ONNX model itself is now loaded from app internal storage
     * (context.getFilesDir()) after runtime download.
     */
    public static final String DICT_NAME = "lang_dict_95.json";
    /** ONNX Runtime environment and session */
    private final OrtEnvironment env;
    private final OrtSession session;

    private static final int WINDOW_MS = 10000;
    private static final int STRIDE_MS = 4000;
    private static final float SILENCE_THRESHOLD = 1e-3f;
    private final int windowSamples;
    private final int strideSamples;
    private final float[] circularBuffer;
    private int writePos;
    private long samplesSinceLastDetect;
    private final Object bufferLock = new Object();
    private final LanguageCandidateTracker tracker = new LanguageCandidateTracker(0.4f, 2);
    private final java.util.concurrent.ExecutorService inferenceExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();
    private boolean inferenceRunning;
    private boolean closed;
    private long generation;

    /** Mapping from model index -> language code (e.g. "en") */
    private final Map<Integer,String> indexToCode;
    /** Mapping from language code -> human readable name */
    private final Map<String,String> codeToName;

    /**
     * Constructs a SileroLanguageDetector.
     *
     * @param ctx        Android context
     * @param sampleRate Audio sample rate (e.g. 16000 Hz)
     */
    public SileroLanguageDetector(Context ctx, int sampleRate)
            throws IOException, OrtException, JSONException {
        Log.i(TAG, "SileroLanguageDetector ctor: start");
        // Convert time-based window sizes into sample counts
        this.windowSamples = (WINDOW_MS * sampleRate) / 1000;
        this.strideSamples = (STRIDE_MS * sampleRate) / 1000;
        // Allocate circular buffer
        this.circularBuffer = new float[windowSamples];

        // Initialize ONNX runtime
        env = OrtEnvironment.getEnvironment();
        OrtSession.SessionOptions opts = new OrtSession.SessionOptions();
        File modelFile = AssetUtils.getRequiredRuntimeModelFile(ctx, AssetUtils.SILERO_MODEL_FILE);
        session = env.createSession(modelFile.getAbsolutePath(), opts);
        opts.close();
        // Load language dictionary
        JSONObject dict = AssetUtils.loadJsonObject(ctx, DICT_NAME);
        if (dict == null) {
            Log.e(TAG, "DICT JSON is null!");
        } else {
            Log.i(TAG, "Loaded DICT JSON with " + dict.length() + " entries");
        }


        indexToCode = new HashMap<>();
        codeToName  = new HashMap<>();

        if (dict != null) {
            Iterator<String> keys = dict.keys();
            while(keys.hasNext()) {
                String key = keys.next();        // model output index
                String[] parts = dict.getString(key).split("\\s*,\\s*", 2);
                String code = parts[0];          // e.g. "en"
                String name = parts.length>1 ? parts[1] : code;
                int idx = Integer.parseInt(key);

                indexToCode.put(idx, code);
                codeToName .put(code, name);
            }
        }
        Log.i(TAG, "indexToCode size=" + indexToCode.size()
                + "  codeToName size=" + codeToName.size());

    }

    /**
     * Capture thread only appends PCM and schedules at most one inference.
     * Audio continues flowing into Vosk even while the classifier is running.
     */
    public void acceptChunk(float[] pcmFloats, java.util.function.Consumer<String> callback) {
        synchronized (bufferLock) {
            if (closed) return;
            for (float sample : pcmFloats) {
                circularBuffer[writePos++] = sample;
                if (writePos >= windowSamples) writePos = 0;
            }
            samplesSinceLastDetect += pcmFloats.length;
            if (inferenceRunning || samplesSinceLastDetect < strideSamples) return;

            samplesSinceLastDetect = 0;
            float[] window = new float[windowSamples];
            int tailLen = windowSamples - writePos;
            System.arraycopy(circularBuffer, writePos, window, 0, tailLen);
            System.arraycopy(circularBuffer, 0, window, tailLen, writePos);
            final long token = generation;
            final CaptionDiagnostics.Session diagnostics = CaptionDiagnostics.current();
            inferenceRunning = true;
            inferenceExecutor.execute(() -> {
                String confirmed = "";
                Prediction prediction = null;
                boolean silent = isSilent(window);
                try {
                    if (!silent) prediction = runDetectOnce(window);
                } finally {
                    synchronized (bufferLock) {
                        inferenceRunning = false;
                        if (!closed && token == generation) {
                            if (diagnostics != null) diagnostics.languageInference(
                                    prediction == null ? null : prediction.language,
                                    prediction == null ? 0f : prediction.confidence, silent);
                            confirmed = tracker.observe(prediction == null ? null : prediction.language,
                                    prediction == null ? 0f : prediction.confidence);
                        }
                    }
                }
                if (!confirmed.isEmpty()) callback.accept(confirmed);
            });
        }
    }

    private static final class Prediction {
        final String language;
        final float confidence;
        Prediction(String language, float confidence) {
            this.language = language;
            this.confidence = confidence;
        }
    }

    /**
     * Computes softmax probability for the winning logit.
     */
    private float softmaxConfidence(float[] logits, int argmax) {
        float max = Float.NEGATIVE_INFINITY;
        for (float v : logits) if (v > max) max = v;

        double sum = 0;
        for (float v : logits) sum += Math.exp(v - max);

        return (float) (Math.exp(logits[argmax] - max) / sum);
    }



    private Prediction runDetectOnce(float[] buffer) {
        try (OnnxTensor input = OnnxTensor.createTensor(env, FloatBuffer.wrap(buffer),
                new long[]{1, buffer.length});
             Result result = session.run(Collections.singletonMap("input", input))) {
            float[][] logits = (float[][]) result.get(0).getValue();
            if (logits.length == 0 || logits[0].length == 0) return null;
            int index = argmax(logits[0]);
            String language = indexToCode.get(index);
            if (language == null) return null;
            return new Prediction(language, softmaxConfidence(logits[0], index));
        } catch (Exception e) {
            Log.w(TAG, "Language inference failed", e);
            return null;
        }
    }

    private boolean isSilent(float[] window) {
        double sumSq = 0;
        for (float sample : window) sumSq += sample * sample;
        return Math.sqrt(sumSq / window.length) < SILENCE_THRESHOLD;
    }

    /**
     * Returns index of maximum element.
     */
    private int argmax(float[] arr) {
        int idx = 0;
        for (int i = 1; i < arr.length; i++) if (arr[i] > arr[idx]) idx = i;
        return idx;
    }

    /**
     * Clears buffers and resets candidate state.
     */
    public void stop() {
        synchronized (bufferLock) {
            ++generation;
            Arrays.fill(circularBuffer, 0f);
            writePos = 0;
            samplesSinceLastDetect = 0;
            tracker.reset();
        }
    }

    /**
     * Converts language code to human-readable name.
     */
    public String getCurrentLangName(String currentLang) {
        if(currentLang==null || currentLang.isEmpty() || !codeToName.containsKey(currentLang)) {
            return "";
        }
        return codeToName.get(currentLang);
    }

    /**
     * Releases ONNX resources.
     */
    @Override
    public void close() {
        synchronized (bufferLock) {
            if (closed) return;
            closed = true;
            ++generation;
            // Close only after any existing ONNX call returns. The environment is shared.
            inferenceExecutor.execute(() -> {
                try {
                    session.close();
                } catch (OrtException e) {
                    Log.w(TAG, "Error closing session", e);
                }
            });
            inferenceExecutor.shutdown();
        }
    }
}
