# CaptionX diagnostics experiment

This branch is isolated from captionx-v2 and uses application ID
`com.example.subtitles.diagnostics`. The installed baseline is not replaced.
The separate app may need its own runtime models and permissions. Do not run
both captioning services at once.

## Phone test

1. Close the original CaptionX and its overlay. Install the debug diagnostic APK.
2. Choose System Audio, Local Vosk, Español source, English target, auto-detect off.
3. Start captions and wait for models to be ready. Play a known Spanish clip
   for about 30 seconds at normal speed.
4. Stop captioning (not just video playback); reopen the diagnostics app.
   Scroll to Session diagnostics and tap Refresh report. Copy or screenshot
   the report. If possible, repeat with Spanish as the target.
5. Compare the source text with reference captions. Avoid sharing private
   audio or text. A fresh session resets these measurements.

## Reading the report

- Captured audio is measured using actual PCM samples at 16 kHz.
- Queue overflow counts discarded chunks; recognizer unavailable is separate.
  Audio deliberately cleared when stopping is not counted as overload.
- Capture-to-dequeue includes time between creating the captured chunk and
  dequeuing it (including language detection if enabled).
- Vosk processing includes time acquiring the recognizer lock, recognition,
  and reading its JSON output; it excludes subsequent text processing.
- Translation callback wait is measured for successful delivered results,
  starting at submission, so it includes any queue wait.
- Replaced translation requests are coalesced partials, not lost PCM.
- Overlay scheduling is measured from the overlay handler accepting the
  latest text to applying it, including status/clear updates; it is not
  an exact physical screen presentation timestamp.
- These stage measurements cannot measure absolute spoken-word-to-screen
  latency. A synchronized reference recording is needed for that.
- Recent text stays in this process's memory only, bounded to a short
  snippet; the baseline already has its own existing logs.
- Counters are diagnostic, not a declaration of translation accuracy.
  Do not infer WER from a dropped-audio percentage.

No changes to the recognizer, its queue capacity, audio capture configuration,
translation model or display throttling are intended. This is instrumentation only.
