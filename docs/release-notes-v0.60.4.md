# Prime Minutes iOS 0.60.4 (52)

- A meeting that needs a model already on its way joins that download at once and shows its progress. "Cancel" on the model card no longer stops a download that a meeting needs.
- A paused model download says "Paused" wherever it is shown, and goes back to its progress when the download resumes.
- "Cancel" on the iOS 26 progress display is also respected just after a low battery has paused the queue: plugging in the charger no longer restarts it.
- When a low battery pauses the queue, the waiting meetings say so in the list and in the queue. The message goes away once the phone is charging, and does not show when no meeting is waiting for the battery.
- When models finish downloading in the background just as iOS ends its background time, the app waits for the queue to stop before it decides what to do next.
