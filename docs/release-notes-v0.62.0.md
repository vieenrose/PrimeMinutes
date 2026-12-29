# Prime Minutes iOS 0.62.0 (58)

New since 0.61.0 (54):

- Find and replace in a meeting: correct a misheard name or term once, in the transcript, title, summary and action items. You see every match first, choose which ones to change, and can undo it all in one step. Open it from the meeting's menu or from the transcript search.
- Shared summaries say that AI wrote them and that they may contain errors: in PDF and Word files, in copied text and on paragraph images. Ask answers have their own Copy and Share, with the same notice.
- Ask uses the same model as the summaries, so there is no second large model to download. Models that are no longer used are removed once the current one is installed, which frees storage.
- The summary model downloads from its own dedicated repository, while keeping existing already-downloaded models on the phone without re-downloading.
- Background recording stays uninterrupted: while a recording runs in the background, queued meetings and summary generation pause so iOS does not stop the recording, and resume automatically when you return to the app. Stopping a recording while away saves the transcript and leaves the summary for the queue.
- On iPhones that cannot run summaries, the download message for search only mentions search.
- iOS 26: when you record while another meeting is being processed, the system's progress display now shows the real progress of that meeting. If the work is stopped, the display says that your progress is kept, and the meeting continues where it stopped when you come back to the app or start it again. A recording you end in the meantime is processed right away.
- iOS 18: an edit in a meeting could be announced but neither shown nor saved. Fixed.
