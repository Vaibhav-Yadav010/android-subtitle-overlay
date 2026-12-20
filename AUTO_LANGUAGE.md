# Automatic language detection experiment

This update is based on the diagnostics build (f16b5a2). The original
captionx-v2 branch is not modified. No recognition model or translation model
is replaced.

- The existing Silero 10-second window and 4-second stride are retained.
  Detection needs two matching confident observations; startup can therefore
  take about 8 seconds or longer, excluding model downloads.
- Silero inference runs on a dedicated worker. A bounded single in-flight
  job prevents a detection backlog.
- Text from an unconfirmed or superseded speech model is suppressed.
- Duplicate model requests do not cancel an in-progress download. A distinct
  request may supersede it, and stop invalidates pending requests.
- A new Vosk recognizer is prepared before replacing the active one.
- ML Kit configuration follows the active, confirmed recognition model.
  Old translation callbacks cannot display text after a language switch.
- Unsupported languages and model-load failures get explicit status text.
  Automatic retry is throttled.
- The report now includes both detected language and ready model language.

## Acceptance tests still required on Android

1. Start auto mode with English target; play a known English clip for at
   least 20 seconds. Confirm English captions and report.
2. Use a clean Spanish clip for 30–60 seconds. Confirm detected and ready
   Spanish, then English captions. Allow first-time model downloads.
3. Repeat another supported language, and switch from Spanish to English
   during playback. Verify no stale translated text or false ready state.
4. Stop during a model load, then restart. Verify no stale model activation.
5. Record a reference clip to measure actual accuracy and end-to-end latency.

This is a correctness experiment, not a verified improvement in word error rate
or a promise of 1.5-second end-to-end latency. The existing model list is finite,
and first-time model downloads require connectivity.

## Follow-up: capture-first startup and signal diagnostics

The capture session now starts before the speech model is ready; auto mode
requests the model only after confirmed language detection. Initial setup
no longer downloads an English speech model unnecessarily; manual language
selection also downloads only its selected model. The startup phase may
discard audio while no recognizer is loaded, which the diagnostics count.

The report includes capture status, aggregate PCM RMS/peak/near-silent share,
and classifier observations, failures and confidence. Non-silent audio
is not necessarily speech. No PCM audio is retained by these measurements.
The classifier still uses its original confidence threshold and timing.
