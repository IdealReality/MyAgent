---
name: media-generation
description: Produce and consume media on the phone — image generation and editing, asynchronous video generation, TTS/STT, transcription of voice notes, and canvas/HTML surfaces for charts and embeds.
category: media
allowed-tools: generate_image edit_image generate_video text_to_speech speech_to_text transcribe_audio_file recognizer_status take_photo show_image canvas_render canvas_read scan_media
---

# Media generation

## Images

- `generate_image(prompt=…)` — one prompt, one image, using the assistant's configured image
  model. Be specific about subject, style, framing and lighting; vague prompts produce generic
  output that costs the same.
- `edit_image(source=<path or uri>, instruction=…)` — change an existing image instead of
  regenerating it. Use this for "make it night", "remove the text", "same scene, red car".
- Results are persisted (gallery + `GenMediaRepository`) and returned as an image part on your
  next turn. `show_image(path)` inlines any local image the same way.
- If the provider answers 404/405 on `/images/generations`, the app falls back to
  `chat/completions` with image modalities once and remembers that per endpoint + model — so a
  first failed attempt can still be a successful generation. Read the envelope.

## Video — asynchronous, minutes, expiring URLs

`generate_video(prompt=…, durationSeconds=…, aspectRatio=…, numOfVideos=…)` submits a task to
whichever video-capable model the existing provider config resolves to (DashScope Wan, Volcengine
Seedance, MiniMax Hailuo, Zhipu, SiliconFlow, or any OpenAI-compatible gateway via `/videos`).

Facts that change how you call it:

- **It takes minutes.** Do not poll in a tight loop or block the conversation on it; issue the
  call, tell the user it is running, and continue with other work.
- **`numOfVideos > 1` is N sequential jobs**, not one batched job — the wait multiplies.
- **Duration is model-tiered, not free-form.** Each vendor snaps or clamps (e.g. fixed 5 s, or
  5/10 only, or 2–12). Ask for the nearest supported value rather than an arbitrary one.
- **Download URLs expire.** The app downloads and persists the clip immediately, so always trust
  the returned local path, never the URL, if you need it again later.
- There is no separate "video provider" setting: the family is inferred from the provider you
  already have a key for.

## Speech in

- `recognizer_status` — free pre-flight: is on-device transcription available, is the mic
  permission held? Call it before the first transcription of a session.
- `transcribe_audio_file(path, language?, timeout_ms?)` — any audio file (Telegram voice notes
  are OGG/Opus, also WAV/MP3/M4A/FLAC), decoded in-process and fed to the platform recognizer.
  Nothing to install. This is the correct path for "what did this voice message say".
- `speech_to_text` — live mic; use when the audio does not exist yet.
- `record_audio` — capture to a file, then transcribe (or hand the file to the user).

## Speech out

`text_to_speech` speaks the text and returns immediately; audio plays in the background. Keep
spoken text short and free of Markdown — symbols are read literally.

## Canvas and HTML

`canvas_render(html=…)` renders an HTML/JS surface (chart, map, interactive embed) and
`canvas_read()` returns what it currently holds. Use it when a static image is not enough but a
native UI is overkill:

- Charts from a data series, maps with markers, small interactive widgets.
- Keep the page self-contained; no build step, no local server.
- When the user only needs a picture, `show_image` or `generate_image` is cheaper than canvas.

## Do not

- Do not describe an image you have not actually generated as if you had.
- Do not re-issue a video job because the first one "seemed slow" — check its path/envelope first;
  a duplicate costs minutes and real money.
- Do not put a media URL in a reply as the deliverable when the app already persisted a local file.
