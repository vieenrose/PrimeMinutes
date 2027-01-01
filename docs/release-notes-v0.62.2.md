# Prime Minutes v0.62.2 (Android)

## Fixes

- Deleting a meeting from its own page now asks for confirmation, and renaming shows a single title editor (#141).
- In "Ask this meeting", the keyboard now closes when you send a question, so it no longer covers the answer (#141).
- A meeting with no speech now says "No speech detected" once instead of twice (#141).
- Player: the speed label stays on one line, the expanded player is no longer duplicated, the waveform has more contrast, chips wrap and the playing line is highlighted (#141).
- Meeting page: more than 3 speakers fold, the top bar stays pinned, and all processing steps show as done in Details afterwards. "Adjust speakers" has a Done button, and Back only leaves that mode (#141).
- Settings sub-pages have a single header, and the search model download has a progress bar and Cancel (#141).
- Smaller layout fixes: transcript line sub-menus, wrapping share formats, plurals, reading width on tablets, citation chips in Ask, Save/Cancel above the keyboard in the summary editor, and the widget picker preview (#141).

## How this build was checked

The signed APK was installed over 0.62.1 on two phones (Galaxy Note10+ and Galaxy A53): no crash, existing meetings kept, and imported audio (Chinese and English) was transcribed and summarized. Some of the smaller visual fixes above were only checked on an emulator.

## Not tried

- Live microphone recording.
- The notification permission request on first use.
- A device with Android 8.

No model weights or runtime dependencies changed since 0.62.1, so updating from it does not re-download models. Updating from a version older than 0.59.0 downloads the newer summary model (about 3.7 GB). Install the APK over the existing app; meetings and subscriptions are kept.
