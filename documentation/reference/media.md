# Speech, songs and pictures

Reference for the router, moved out of `CLAUDE.md` (Ai-router#46). A section named in quotes
that isn't in this file is found through the table "Reference by topic" in `CLAUDE.md`.

## Text to speech (cluster-build#19)

`POST /v1/audio/speech` `{"input", "voice"?}` (`speech/SpeechController`, settings in
`tts.properties` as `tts.*`) speaks the input with the mlx-audio server on defiant's loopback
(`cluster.tts.url`, launchd agent `net.blantz.tts`, set up by `cluster-build/ops/tts/install.sh`).
The router adds the model (Qwen3-TTS Base) and the voice's reference clip and transcript
(`tts.voices.<name>.ref-audio`/`ref-text`); an unknown or missing voice gets `tts.default-voice`
(`spock`), so OpenAI clients' "alloy" works. `model` and `response_format` are ignored: the answer
is always WAV. 400 for no input or more than `tts.max-input-chars` (1500); 503 when
`cluster.tts.url` is blank or the server fails. Counts `airouter_tts_total{result}`. No node gate:
the server queues its own requests.

## On the 36 GB Studio: songs and pictures take turns (cluster-build#93)

Since cluster-build#93 both servers are on studio3 (10.0.1.245, M4 Max, 36 GB), with no chat model
beside them: `cluster.music.swap-backend` and `cluster.art.swap-backends` are blank, so
`MusicSwap` and `ArtSwap` unload nothing and the plan and code models stay loaded on the 64 GB
Studio through every song and picture. What follows under the two headings below about making
room describes the 64 GB Studio and applies again if the addresses go back there.

studio3 can't hold both servers' models (a song 23 to 25 GB and 38 GB at its end, a slide 21 GB, a
cover more; measured 2026-12-30), so with `media.take-turns` (`cluster.media.take-turns=true`)
`registry/MediaTurns` has them take turns: songs run together and so do pictures, but a song
never beside a picture. The first of a kind asks the other kind's server for its memory
(`POST /unload`; each controller registers its server's call), and a request waits while the other
kind is in flight, up to its own `music.timeout` or `art.timeout`, then gets 503
(`result="busy"`). A kind that waits is owed the next turn, so a run of pictures can't keep a
song out. The art server keeps its model for a day there (`ART_IDLE` in `ops/art/install.sh`), so
pictures from several apps don't each pay for a load, and loses it only when a song begins.

## Song generation

`POST /v1/audio/music` `{"prompt", "lyrics", "duration"?, "bpm"?, "format"?}`
(`music/MusicController`, settings in `music.properties` as `music.*`) answers the song's audio
(`audio/mpeg`; `format` wav or flac for those) once it is made, a minute or two later. `prompt` is
the style (genre, instruments, voice, mood), `lyrics` the words with `[Verse 1]`-style tags,
`duration` seconds (10 to `music.max-seconds`, default 60), `bpm` 30–300 or left to the model.
Music Maker is the caller. The song is made by ACE-Step 1.5 on the 64 GB Studio (`cluster.music.url`,
launchd agent `net.blantz.music`, set up by `cluster-build/ops/music/install.sh`) through its job API
(`music/MusicServer`: `/release_task`, `/query_result`, `/v1/audio`). 400 for a missing or too long
prompt or lyrics or an unknown format; 503 when `cluster.music.url` is blank, the server doesn't
answer `/health` within `music.ready-timeout`, or the job fails or outlasts `music.timeout`. Counts
`airouter_music_total{result}`.

ACE-Step's models take about 23 GB while a song is made, which doesn't fit beside both of that
Studio's chat models, so `music/MusicSwap` unloads the model of `music.swap-backend` (`ultra-code`)
before the first song (`keep_alive` 0, about 3 s) and tells `BackendHealthMonitor` to leave it
unloaded (`hold`). ACE-Step can't unload its models, so its wrapper on the Studio restarts it after
eight idle minutes (loading them costs the first song 23 to 43 s, so they are kept between the
songs of a sitting; cluster-build#92); `MusicSwap.release` (every `music.release-check-ms`) loads the chat model again
once no song is in flight and `/health` reports no models loaded or doesn't answer, or
`music.release-after` (10 min) after the last song regardless.

Since Ai-router#41 the swap goes through the node's gate (`registry/ModelSwap`, `NodeGate.reserve`):
- **Making room**: the first job reserves each model at the gate at `background` priority, which
  waits for the model's requests in flight (and those ahead of it in the line) to finish, then
  unloads it. Past the node's `max-wait` the job gets 503 (`result="busy"`) and nothing is unloaded.
- **While the models are out**: a request for one of them waits in the gate's line (the dashboard
  shows the model as "out for a song or picture"; `/api/gates` has `reserved`) and gets the gate's usual 503 after `max-wait`; it no longer loads
  the model beside the server's.
- **Requests before jobs**: while a request waits, a new job doesn't join a hold that has no job
  in flight, or one older than `music.max-hold` (15 min): it waits until the models have been back
  in use, so the waiting requests run first and the job then makes room again.
- **After a restart**: at startup (`ApplicationStartedEvent`, before the warmup) a server that
  still holds its models has the hold taken up again (`adopt`), so the warmup and the health
  probes leave the chat models unloaded until it is done. The hold itself is in memory only; the
  server's `/health` is what it is rebuilt from. The caller's request is still lost with the
  restart, and nothing cancels the job on the server.
When a request waits for the model and no song is in flight, the router asks the wrapper for the
memory (`MusicServer.unload`: `POST /unload` at `music.control-url`, the wrapper's own port), so
the request waits for the song and a few seconds more, not the wrapper's idle time. With a blank
`music.control-url`, or a wrapper from before cluster-build#92, it waits out the idle time.

## Picture generation

`POST /v1/images/art` `{"kind", "prompt", "width"?, "height"?, "seed"?, "image"?}` (kind `poster` needs `image`, a photo as base64, and is 832x1216 by default) (`art/ArtController`,
settings in `art.properties` as `art.*`) answers the picture as `image/png` once it is made: under a
minute for a slide, five to six minutes for a cover, longer when other pictures are queued or a
model has to load. `kind` is `slide` (Z-Image Turbo, default 1280x720) or `cover` (Qwen-Image 2512,
default 1024x1024); `width` and `height` are multiples of 16 from 256 to 1536; without a `seed` the
router picks a random one. Music Maker is the caller. The picture is made by the art server on
the 64 GB Studio (`cluster.art.url`, launchd agent `net.blantz.art`, set up over ssh by
`cluster-build/ops/art/install.sh`) through its `POST /generate` (`art/ArtServer`); it keeps one
model in memory, makes one picture at a time and ends itself after five idle minutes to free the
memory. 400 for an unknown kind, a missing or too long prompt (`art.max-prompt-chars`, 2000) or a
size it can't make; 503 when `cluster.art.url` is blank, the server can't be reached, fails or
outlasts `art.timeout` (15 minutes). Counts `airouter_art_total{result}`. A picture takes no gate
slot (the server queues its own requests), but making room for it goes through the gate (below).

A slide's model takes about 21 GB and a cover's up to 49 GB at its end; beside the Studio's
planning (20 GB) and coding (17 GB) models that ended in up to 49 GB of swap (measured
2026-12-13, `cluster-build/ops/art/README.md`). So `art/ArtSwap` makes room while pictures are
painted, as `MusicSwap` does for songs (both are `registry/ModelSwap`): the first picture unloads
the default model of each backend in `art.swap-backends` (`ultra-plan`, `ultra-code`; the second
critic uses the planning model there, so it waits too). `ArtSwap.release` (every
`art.release-check-ms`) loads the backends' models again once no picture is in flight and the art
server holds no model (`/health`'s `loaded`), or `art.release-after` (10 minutes) after the last
picture. The coding model is also what songs unload: `BackendHealthMonitor` counts the holds, and
a swap's release leaves a model out that the other still holds (the gate counts the reservations
the same way). A plan, code or review request in between waits at the gate, and requests come
before pictures, as for songs above (`art.max-hold`); when a request waits and no picture is in
flight, `ArtSwap.release` asks the art server to give its memory back at once (`POST /unload`,
`ArtServer.unload`; a server without the call frees it after its five idle minutes).
`art.unload-url` and `art.unload-model` name one more model to unload (Flux, while the
art server shared defiant with it; blank now). Blank settings: nothing is unloaded.
