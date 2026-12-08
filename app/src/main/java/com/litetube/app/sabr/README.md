# `com.litetube.app.sabr` — SABR playback (Phase 2, v1.14.0)

## Attribution

LiteTube is GPL-3.0, and so is the code this package is adapted from. The
parser, manifest, client and chunk-source files in this package are
adapted from **libre-tube/LibreTube, master `21f35280`
(29 Nov 2026)**, GPL-3.0, under these paths upstream:

- `app/src/main/java/com/github/libretube/player/parser/` →
  `com.litetube.app.sabr.parser`
- `app/src/main/java/com/github/libretube/player/manifest/` →
  `com.litetube.app.sabr.manifest`
- `app/src/main/proto/` (27 files, 756 lines) → `app/src/main/proto/`
  (copied verbatim; generated `lite` Java via the protobuf Gradle plugin)

Upstream carries no per-file licence headers, so this note (plus the header
comment in each ported file) is the attribution. LiteTube's own GPL-3.0
`LICENSE` is unchanged. Do not strip this note.

## What was adapted, not pasted

- **Parser (`parser/`)**: package rename only. `UmpParser`, `CompositeBuffer`,
  `Xtags` are line-for-line ports, including the two unit tests.
- **Manifest (`manifest/`)**: `AdaptationSet` is a rename-only port.
  `Representation` and `SabrManifest` are **rewrites**: upstream builds them
  from LibreTube's `PipedStream` / `Streams` DTOs, which LiteTube does not
  have. They are built here from the PipePipe fork extractor's
  `YoutubeSabrInfo.Format` + `VideoStream` / `AudioStream` instead. See the
  header comments in those two files for the exact field mapping.
- **Client + player (`parser/SabrClient.kt`, `player/`) — stage 2**: the
  protocol client, chunk source, data source, media period and media source
  are ports of LibreTube's, with two deliberate LiteTube changes — the
  streaming UMP read (no whole-batch buffering; see `SabrClient`'s header)
  and the preserved SABR exception cause in `SabrDataSource.open()` (see
  its header). The visionOS client identity (User-Agent,
  `StreamerContext.client_info`) lives in `SabrClient`.
- **Glue — stage 3 (v1.14.0)**: the SABR stack is wired into the app, not
  in this package — `PlayerManager.playSabr()` (builds the
  `SabrMediaSource` via its Factory and hands it to
  `setMediaSource()`), `MainActivity.PlaybackSource.Sabr` (SABR branch in
  `playbackSourceFor()`, SABR-first error policy in `onPlayerError()`,
  SABR Dash heights in the quality menu, audio-only SABR via
  `PlaybackService.EXTRA_SABR_PAGE_URL`), the real info reloader in
  `YoutubeRepository` (`fetchSabrInfoForReload`), and SABR-aware
  selection in `QualitySelector` (`requireUrl = false`). See those files'
  `(v1.14.0)` comments.

## FormatId mapping (fork → `misc.Common.FormatId`)

Claimed to mirror the fork extractor's own encoder
(`SabrProto.formatId`, PipePipeExtractor `d949debb`) — see the G0
note below; the `d949debb` file:line verification is still open.

| FormatId field | Fork source | Rule |
|---|---|---|
| `itag` | `YoutubeSabrInfo.Format.itag` (`ItagItem.id`) | Always sent |
| `last_modified` | `Format.lastModified` (primitive `long`) | Sent only when `> 0`; the fork stores `-1` when the player response omits it, and `-1` would encode as a huge uint64 |
| `xtags` | `Format.xtags` (nullable `String`) | Sent only when non-empty |

Upstream's version used `!!` on all three fields; the fork's fields are
nullable / sentinel-valued, so the port guards instead of crashing.

### G0 verification (v1.14.3 Stage II, item 32) — UNVERIFIED at `d949debb`

The fork's `SabrProto.java` could **not** be read at commit `d949debb`:
the GitHub API tree request for
`waseemchuhan676-spec/PipePipeExtractor@d949debb` was denied
(HTTP 403, rate-limit), and that commit object is not in the local
fork clone (`~/workspace/pipepipe-fork` is at `5303096`). Per the spec,
the pass does not block on this — the current mapping stays
(spec item 46).

What *is* known (not a substitute for the `d949debb` verification):
- The true path is
  `extractor/src/main/java/org/schabi/newpipe/extractor/services/youtube/sabr/protocol/SabrProto.java`
  (the assumed `sabr/SabrProto.java` path 404'd before — it lives under
  `sabr/protocol/`).
- In the local clone (`5303096`, a different commit),
  `SabrProto.formatId` (`:62-70`) encodes field 1 = itag (always,
  int32), field 2 = lastModified (uint64, only when `> 0`), field 3 =
  xtags (string, only when non-empty) — which matches
  `Representation.formatId()` (`Representation.kt:63-75`) exactly.
  That is a cross-check against a neighbouring commit only; it does
  not verify `d949debb`.

## Versions (stage 0)

- protobuf Gradle plugin **0.9.6**, protoc **4.35.1** (not LibreTube's
  4.33.5 — see below), `option("lite")` Java generation.
- Runtime is `protobuf-java:4.35.1`, declared explicitly in
  `app/build.gradle.kts`. It is the same artifact/version the PipePipe fork
  extractor already pulls in transitively. `protobuf-javalite` and
  `protobuf-kotlin-lite` are **deliberately not added**: protobuf-java
  already contains the lite runtime classes (`GeneratedMessageLite`, ...),
  so adding javalite would duplicate `com.google.protobuf.*` classes and
  fail the build at dex time. The ported code uses only the Java generated
  API, so no Kotlin protobuf runtime is needed. protoc 4.35.1 matches the
  runtime exactly; the `.proto` files compile identically under it.

## Route note

This package ports LibreTube's `SabrClient` route. It must **not** be mixed
with the fork extractor's own `YoutubeSabrSession` / DASH-manifest route
(the PipePipe app's approach): the two session models are incompatible.
The fork is used here only as the *source* of stream data
(`StreamInfo` / `YoutubeSabrInfo` / `Format`) and, from stage 3, of
poTokens via LiteTube's Phase 1 `PoTokenGenerator`.
