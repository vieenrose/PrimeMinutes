# Prime Minutes iOS 0.62.2 (60)

New since 0.62.1 (59):

- Removing a meeting from the processing queue now keeps the transcript produced so far. A meeting with no transcript yet says so instead of "No speech detected". (A meeting removed during transcription keeps only the transcribed part; Re-transcribe redoes it from the audio.)
- With large text sizes, the source chips, date, "Received" row, paused queue rows and the rename field are no longer clipped or hidden.
- The library has a single filter row, with the status filter in an icon menu.
- The notification permission request no longer appears over the consent sheet, and is still asked on a first file import.
- Delete actions in swipe menus are shown as destructive instead of blue.
- Adjusting speaker boundaries now has a visible way to finish.
- Summary headings no longer end in 的.
- Search highlights matches, shows results while typing, and snippets no longer show "##".
- Default meeting titles no longer produce collection suggestions.
- When microphone access is denied, a link to Settings is shown.
- Landscape has a smaller footer and shows the meeting title in the navigation bar.
