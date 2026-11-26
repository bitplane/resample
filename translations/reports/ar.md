# Arabic (ar)

Translated all 594 entries into Modern Standard Arabic. The import accepted all six Android plural forms and reported no warnings.

- The round trip changed 22 entries, including four keyword lists. It clarified pitch versus brightness in Speed, the 32-bit float headroom, the sample-rate explanation and the distinction between clipped samples and deleted audio. It also made the noise estimation button an action and sharpened descriptions of modulation effects.
- Reverb uses «ارتداد الصوت» and echo uses «الصدى». The meter retains the studio label `CLIP` to fit the indicator. A fluent audio editor should check the short labels for fade in and fade out, compressor knee, and distortion drive.
- Check right-to-left layout on a device, especially stereo channel labels, numeric units, percentages and the two-line recording hint. The Arabic time-entry example uses `٫` as required by the brief, but the current parser accepts only a period or comma.
