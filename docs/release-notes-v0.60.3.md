# Prime Minutes v0.60.3 (Android)

## Fixes

- Resume right after Stop, while the summary was being written, now continues the summary. On some phones processing ended at once and Resume had to be tapped again.
- An audio file shared to the app while a waiting meeting is being transcribed is no longer lost.
- A recording or an import that is interrupted by another one is always kept and waits in the queue, once.
- Stopping an import in its first second no longer puts the audio of another meeting at risk.
- A meeting of one second or less can be processed by hand. It used to stay "ready to process".
- A recording recovered after the app was closed by force keeps its date and its bookmarks, and is still shown as a recording.
- Starting a recording while another job is ending no longer leaves the recording with the wrong background status, or a download line stuck in the notification.

Summary and speech models are unchanged. Install the APK over the existing app; meetings and models are kept.
