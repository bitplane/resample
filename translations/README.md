# Translations

English (British) in `app/src/main/res/values/strings.xml` is the only text edited by hand. Every
other language lives here as data: `CODE.json`, each entry stamped with a hash of the English it was
translated from. The build turns these into Android resources, keeping only entries whose English
hasn't changed since, so a stale translation never ships: that string shows in English until it's
translated again. Changing English costs nothing day to day.

- `locales.json`: the 76 languages, from Play Console's store listing list, and the Android resource
  folders each fills.
- `notes.json`: translator notes for every string (by name pattern, or for one string).
- `glossary.json`: core terms to settle first and use consistently; `glossary/CODE.json` holds
  each language's.
- `CODE.json`: a language's translations. Written by `tools/translations.py import`, not by hand.
- `reports/CODE.md`: what a translation run flagged for a person to look at.

```sh
python3 tools/translations.py status          # what's done, stale or missing, per language
python3 tools/translations.py status --strict # the same, failing if anything's incomplete (releases)
python3 tools/translations.py export de-DE    # work file of what German needs
python3 tools/translations.py import de-DE    # validate and merge it
python3 tools/translations.py check           # validate everything (CI)
```

Releases fail while any language is incomplete. To release anyway, with the gaps in English, set
the repository variable `ALLOW_INCOMPLETE_TRANSLATIONS` to `true`.

## The translation job

This is the brief for whoever (or whatever) translates: usually an agent run in a branch before a
release, once the English is settled. Work one language at a time, CODE being its code in
`locales.json`. Only what's missing or stale is ever exported, so a run after a small English
change is small.

### 1. Export

```sh
python3 tools/translations.py export CODE
```

This writes `translations/work/CODE.todo.json`: the entries that need doing, each with its English,
its translator `note`, and (if the English changed since) the `previous_translation`. It also
carries the glossary and the plural forms the language uses.

### 2. Glossary first

If `translations/glossary/CODE.json` doesn't exist, make it: every term in `glossary.json`,
translated as this language's software and audio people say it, as `{"term": "translation"}`. Use
these terms the same way in every string. Inconsistent terms are the commonest fault in translated
apps, and the round trip below can't catch them.

### 3. Translate

Fill in `"translation"` for every entry, following its note. Then save the file as
`translations/work/CODE.done.json`.

- **Plain strings:** a string. Keep every placeholder (`%1$s`, `%2$d`, `%1$.1f`, `%%`) exactly, in
  whatever order the sentence needs. Keep symbols the note mentions (●, ⋮, …). Keep units (dB, Hz,
  kHz, ms, LUFS, kbps) as they are. Use the local decimal mark in examples.
- **Plurals:** an object of quantity to string, with every form in `plural_forms` and always
  `other`. Each keeps the placeholders.
- **Keyword lists** (names ending `_keywords`): a list of the words someone using this language
  would type to find that effect or setting. Not a translation of the English list: write the
  language's own, as many as it needs, including English studio terms where people use them.
- Match the tone of the English: plain, short, friendly. Buttons and labels short enough to fit.
- Proper names stay: Resample, Silero, Freeverb, Paulstretch, WAV, FLAC, MP3, Opus.

### 4. Back-translate, without looking at the English

For each translated string, translate it back into English fresh, as if you'd never seen the
original. Keep these somewhere outside the work file.

### 5. Compare meaning, and fix

Compare each back-translation with the original English. A different wording that means the same
is fine. Flag a change of meaning, a lost or added detail, a change of tone or register, or anything
that reads as a different action (an editing app's "Cut" isn't "to wound"). Fix the translation and
check again. After three rounds, stop, keep the best version, and list it in the report instead.

For keyword lists, back-translate each word and check it relates to the effect or setting; drop or
replace any that don't.

### 6. Import

```sh
python3 tools/translations.py import CODE
```

This rejects entries with broken placeholders or plurals (fix them and import again) and warns
about very long labels and missing plural forms (fix them if you can). Don't edit `CODE.json`
directly: import stamps each entry with the English it matches.

### 7. Report

Write `translations/reports/CODE.md`: the strings you're least sure of, what the round trip
flagged and how you settled it, terms with no good equivalent, and anything a fluent person should
check. Keep it short.

### 8. Check and commit

```sh
python3 tools/translations.py check
python3 tools/translations.py status CODE
```

Commit `CODE.json`, `glossary/CODE.json` and `reports/CODE.md` together, one language per commit.
`translations/work/` isn't committed.

## Small updates

After the first run, most changes are a few strings: a reworded label, a new effect. Doing those one
language at a time would spend most of the effort re-reading this brief 76 times, so do them in one
pass instead:

```sh
python3 tools/translations.py export --all   # translations/work/all.todo.json
```

The file lists, per language, only what's missing or stale. Each entry carries just the glossary
terms its English uses, already translated for that language. A term marked "not settled yet"
needs adding to `glossary/CODE.json` first. Then, for every language in the file, the same steps as
above for its few entries: translate, back-translate blind, compare meaning, fix. Fill in
`"translation"` in place and save as `translations/work/all.done.json`, then:

```sh
python3 tools/translations.py import --all
python3 tools/translations.py check
```

Commit every changed `CODE.json` (and any glossary additions) as one commit. If the round trip
flagged anything worth a person's look, add a dated line to that language's report.
