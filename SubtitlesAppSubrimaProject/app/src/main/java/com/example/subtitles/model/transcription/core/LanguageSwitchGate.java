package com.example.subtitles.model.transcription.core;

/** Called under the owning transcriber's lock. Duplicate requests must not invalidate in-flight work. */
public final class LanguageSwitchGate {
    public static final long IGNORE = -1L;
    private long generation;
    private String pending = "";

    public long request(String language, String activeLanguage) {
        if (language == null || language.isEmpty()) return IGNORE;
        if (language.equals(pending)) return IGNORE;
        if (language.equals(activeLanguage)) {
            if (!pending.isEmpty()) cancel();
            return IGNORE;
        }
        pending = language;
        return ++generation;
    }

    public boolean isCurrent(long token) { return token == generation; }

    public void complete(long token) {
        if (isCurrent(token)) pending = "";
    }

    public void cancel() {
        ++generation;
        pending = "";
    }
}
