# Prime Minutes v0.59.1 (iOS)

## What changed

- **Meeting titles end cleanly.** A title longer than the limit used to be cut in the middle of a word (for example "…並規劃搬"). It is now cut at the end of a phrase — at punctuation, a space or before a conjunction — and never ends on a dangling fragment, a comma or an open bracket. Titles that fit are unchanged.
- **Fewer mainland word forms in Traditional Chinese minutes.** Words the transcript spells in mainland form, such as 網絡, 視頻 or 軟件, now read 網路, 影片, 軟體 in the summary and title, and issuing cards (發卡, e.g. 門禁卡三月四號發卡) is no longer written as 髮卡 (hair clip). The transcript itself still keeps the words that were said.
- **No stray foreign letters or broken spacing in Chinese titles and minutes.** A stray Korean or Japanese letter, a space between two Chinese characters, or a character written twice by mistake ("優優") in the title is now removed; a stray Korean letter no longer keeps the title in Simplified Chinese.

## Known issues

- #10 (open): some sentences may not match what was said exactly, and a section can repeat a fact it already gave — tap the time references to check.
- #11 (open): the model is trained and measured on Traditional Chinese meetings; English summaries are not yet a measured target.

## Install

Install TestFlight, then open the public test link from the README. iOS 17.0 or later.
