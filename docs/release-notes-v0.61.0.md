# Prime Minutes v0.61.0 (Android)

## New

- Share one paragraph of a summary as an image. Long-press the paragraph, then choose Share as image: a preview shows exactly what will be sent. The image holds the meeting title, the paragraph, its times and the app name, nothing else. It is made on the phone, without a network. A long paragraph goes on in further images instead of being cut (#102).
- The same long press copies the paragraph or opens the summary for editing.

## Fixes

- New summaries no longer contain the notes the model sometimes wrote to itself, such as a reminder of its word count, nor a repeated plan line. Summaries already saved are not cleaned.
- Stop while the summary model is being downloaded or prepared no longer lets the model load afterwards, and the status line no longer shows the download. The downloaded file is kept.
- Stop in the first moments of an import, while the file's details are read, no longer loads the speech model.
- Saying Cancel or Later to a file shared with the app removes only that file. An earlier interrupted import and its progress stay.
- Importing the same file again no longer leaves the offer to resume its interrupted import on screen.
- An import that was fully transcribed and saved is not imported a second time if the app is closed by force right after.
- After you cancel an import, the status line no longer stays on "Importing…" when nothing else is running.

## Not tried

- Sending an image by hand to another app: the system share sheet was opened with the images on a phone, but nothing was sent.
- A device with Android 8.

The summary model (Prime6 v2 RC2) and the speech models are unchanged. Install the APK over the existing app; meetings and models are kept.
