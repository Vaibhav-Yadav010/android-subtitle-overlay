package com.example.subtitles.model.language;

/** Two consistent, confident observations are required, including initial English. */
public final class LanguageCandidateTracker {
    private final float minConfidence;
    private final int required;
    private String candidate = "";
    private int count;

    public LanguageCandidateTracker(float minConfidence, int required) {
        this.minConfidence = minConfidence;
        this.required = Math.max(1, required);
    }

    public String observe(String language, float confidence) {
        if (language == null || language.isEmpty() || !Float.isFinite(confidence) || confidence < minConfidence) {
            reset();
            return "";
        }
        if (language.equals(candidate)) {
            count = Math.min(required, count + 1);
        } else {
            candidate = language;
            count = 1;
        }
        return count >= required ? candidate : "";
    }

    public void reset() {
        candidate = "";
        count = 0;
    }
}
