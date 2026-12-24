# Prime Minutes iOS 0.60.2 (50)

- Importing a long video goes on for a while after you leave the app; if iOS interrupts it, it starts again when you come back instead of failing.
- Model download progress no longer freezes when a download resumes after a reused file had to be fetched again.
- When the models finish downloading while the app is in the background, a waiting meeting starts being transcribed right away, for the short time iOS allows. If work remains, one notification tells you to open the app; nothing is lost in between.
