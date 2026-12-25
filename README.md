# Audio Player with Smartwatch Subtitles

An Android audio player for language lessons that shows the current sentence on a Wear OS smartwatch.

You listen to a lesson on the phone (with earphones), and the watch shows the text that is being spoken
right now: Dutch left-to-right, Persian right-to-left, in large letters. You can see how a new word is
spelled without taking out the phone.

> Status: in development.

## How it works

The project has two apps in one Gradle project:

| Module  | Runs on              | What it does |
|---------|----------------------|--------------|
| `phone` | Android phone        | Plays an MP3 lesson with its JSON timeline. Play / Pause / previous segment / next segment. Keeps playing with the screen off. Optional: repeat the lesson when it ends, open the watch app when playback starts. Sends the current segment's text to the watch and shows it on the phone. |
| `wear`  | Wear OS watch        | Shows the received text in large letters and keeps the screen on while a lesson plays. Controls the phone (see below). |

Watch controls:

| Control                     | Action |
|-----------------------------|--------|
| ⟲ (middle button)           | Play the current segment again from its start. |
| Long-press ⟲                | Loop the current row on / off. |
| Swipe up on the text        | Show its translation for 5 s (swipe down: back to the text). |
| ⏮ / ⏭                       | Play the previous / next segment. |
| Tap the text                | Play / pause. Also works when the phone app is not open: the phone continues the last lesson. |
| Touch bezel (Galaxy Watch)  | Clockwise: next segment. Counter-clockwise: previous segment. |

To open the watch app from the watch face, add the "Lesson Subtitles" complication to a slot of the
watch face (long-press the watch face → Customize → Complications).

The phone and the watch talk through the Wearable Data Layer API (`MessageClient`, `ChannelClient`).
For this to work, both apps use the same `applicationId` and are signed with the same key.

## Lessons folder and playlists

The phone app works with one **lessons folder** that you choose once (Library tab). The folder and
all its sub folders are scanned for audio files, sorted by name (`gang9` comes before `gang11`).

- **Library tab:** all lessons, grouped by sub folder. Tap a lesson to play its sub folder from there.
  Long-press to select lessons and add them to a playlist. Pull down to scan again.
- **Playlists tab:** your own playlists. Create, rename, delete; open one to play from any lesson,
  drag ≡ to reorder, ✕ to remove a lesson.
- **Player tab:** ⏮ Lesson / Lesson ⏭ move through the playlist (or sub folder). The settings below
  are under **⚙ Settings**. "At the end" sets
  what happens when a lesson ends: stop, repeat the lesson, play the next lesson, or play the next
  lesson and start again after the last one. "Speed" plays slower or faster (0.5× to 2×) without
  changing the pitch; the text on the phone and the watch stays in sync.
- "While Persian is spoken, keep showing the text before it" (on by default): during a Persian
  segment the phone and the watch keep showing the Dutch/English/German text before it.
- "Keep the watch app on screen while playing" (on by default): if the watch face or another app
  covers the watch app while a lesson plays, the phone opens it again after 3 seconds. Pause to leave.
- Every lesson remembers where you stopped and continues there next time (also after closing the
  app); a lesson that was played to the end starts again from the beginning. Drag the bar on the
  Player tab to go to any point, for example back to the start.
- When the app opens, the last lesson is loaded (paused) at its position.
- **Silence and repeats** (Player → Settings): *Silence after Dutch* and *Silence after Persian*
  multiply the silences in the file (`speech_end` to `end`), for example 1.5× makes a 6 s silence
  9 s. *Dutch repeats* plays each Dutch segment exactly that many times; identical Dutch segments
  right after each other in the file count as one. The MP3 is not changed: the player only jumps
  inside it (a longer silence plays the file's own silence again), so the seek bar and the watch
  subtitles keep working. With everything "as in the file" playback is unchanged.
- **Translation:** tap the text on the Player tab to show its translation under it; tap again to
  hide it. It hides by itself when the text changes. Old timelines without `translation` show the
  text of the other language in the same row.
- **🔁 Loop row** (Player, or long-press ⟲ on the watch): plays the current row again and again
  until it is pressed again, or until you go to another row.
- **Saved tab:** tap the subtitle on the watch (or Save in the Player) to save the word or sentence
  that is shown, with its translation. Only that segment is saved, not the whole row: the app plays
  its audio and, if the lesson also speaks the translation, that audio too, in the order you choose
  (Persian → Dutch or Dutch → Persian). Old lessons without translations save the Dutch/Persian
  pair of the row. Each lessons folder keeps its own `saved/saved_phrases.json`; **⋮ → Show all
  folders** lists the saved phrases of every lessons folder you have chosen, and **⋮ → Show only
  today** shows and plays only today's phrases (nothing is deleted).
- If the lesson does not speak the translation, the Saved tab reads it with the phone's
  text-to-speech (free, offline; made once and cached). For Persian, install a TTS engine with a
  Persian voice, e.g. the free *sherpa-onnx TTS Engine* with a Piper `fa_IR` voice, or *eSpeak NG*;
  the app finds any installed engine that speaks the language.

Playlists are saved in the lessons folder, in `playlists/<name>.json`, so they survive a reinstall and
can be edited on a computer. Lesson paths are relative to the lessons folder:

```json
{
 "name": "New words chapter 11",
 "lessons": [
  "gang11/gang11_output9_learn_test_2026-11-19_21-03-01.mp3",
  "gang12/gang12_output1_learn_2026-11-25_20-10-44.mp3"
 ]
}
```

A lesson that was moved or deleted is shown as "Not found" in the playlist and skipped when playing.

## Lesson files

Each lesson is an audio file (usually MP3) with a JSON timeline. The app looks for the timeline in
this order:

1. **Inside the MP3:** an ID3v2.3/2.4 tag with a `TXXX` frame whose description is
   `SHADOWING_TIMELINE`; its value is the JSON on one line (UTF-8). No other file is needed.
   New lessons only use this.
2. (Old lessons) A JSON file with the same name in the same folder (`lesson.mp3` + `lesson.json`).
3. (Old lessons) A JSON file in the same folder whose `"audio"` field is the audio file's name.

A lesson without any timeline plays without subtitles. To check the tag on a computer:
`ffprobe -v error -show_entries format_tags=SHADOWING_TIMELINE -of default=nw=1:nk=1 lesson.mp3`

Example JSON:

```json
{
  "format": "shadowing-timeline",
  "version": 2,
  "audio": "lesson.mp3",
  "duration": 120.5,
  "segments": [
    {"start": 4.128, "speech_end": 6.216, "end": 8.304, "row": 2, "tag": "a", "lang": "nl", "text": "de cursus",
     "translation": {"lang": "fa", "text": "دورهٔ آموزشی"}}
  ]
}
```

| Field        | Meaning |
|--------------|---------|
| `start`      | Time (seconds) when the speech starts. |
| `speech_end` | Time when the speech ends. From here to `end` is a pause for the listener to repeat. |
| `end`        | End of the segment; equal to the next segment's `start`. |
| `row`        | Line number in the lesson (one exercise). |
| `tag`        | Speaker tag. |
| `lang`       | Language code: `nl`, `fa`, `en` or `de`; Persian (`fa`) is shown right-to-left. Old timelines (no `version`) use `dutch`, `persian`, `english`, `german`. |
| `text`       | The text to show. |
| `translation`| Optional (version 2): `{"lang", "text"}`, the translation of `text`. Used by the Saved tab. |

A segment is shown from its `start` until the next segment's `start`, including the pause.

## Building

The APKs are built by GitHub Actions; Android Studio is not needed.

1. Create a signing keystore once (for example with `keytool`). Never commit it, and keep a backup:
   a new key means the apps must be uninstalled and installed again.
2. In the GitHub repository, open **Settings → Secrets and variables → Actions** and add:

   | Secret              | Value |
   |---------------------|-------|
   | `KEYSTORE_BASE64`   | The keystore file, base64-encoded. |
   | `KEYSTORE_PASSWORD` | The keystore password. |
   | `KEY_ALIAS`         | The key alias. |
   | `KEY_PASSWORD`      | The key password. |

3. Push to `main` (or start the workflow by hand on the **Actions** page). The workflow
   [`.github/workflows/build.yml`](.github/workflows/build.yml) builds both signed APKs.
4. Every build is published as a GitHub release (tag `build-<number>`) with
   `lesson-subtitles-phone.apk` and `lesson-subtitles-watch.apk`. The APKs are also on the run's
   **Artifacts** section on the **Actions** page.

## Updating

- **Phone:** tap **Check for update** in the app. It reads the latest GitHub release, downloads the
  new APK and opens the Android installer (one tap to confirm). The first time, Android asks you to
  allow this app to install apps.
- **Watch:** in the same dialog, tap **Update watch**. The phone opens the watch app, downloads the
  watch APK and sends it to the watch, which asks you to confirm. The first time, the watch asks you to
  allow this app to install apps. Watch apps older than 0.1.2 cannot receive updates yet and must be
  installed by hand once (see below).

Both APKs must be signed with the same key, otherwise the phone and the watch cannot talk to each other.

## Installing

**Phone:** open the downloaded `phone` APK and allow installing from unknown sources.

**Watch (without a PC):**
1. On the watch, turn on Developer options (tap the software version several times in
   Settings → About watch → Software).
2. In Developer options, turn on ADB debugging and Wireless debugging.
3. On the phone, use an app such as *Bugjaeger* or *Wear Installer 2* to connect to the watch and
   install the `wear` APK.

## Ideas for later

- Setting for text size.
- Open the newest lesson from a fixed folder.
- Show the row's Persian under the Dutch.
