---
description: PixelTune Android coding, UI/overlay layout, performance, compatibility, data, and attribution guardrails.
---

# PixelTune Agent Guidelines

Follow these project-specific invariants when modifying this repository (`compileSdk = 35`, `targetSdk = 35`, `minSdk = 29`, `kotlin = "2.4.21"`, `agp = "8.13.2"`, default branch `perf/animation-frame-budget-v3`).

## UI, Layout & Feature Preferences

- **Preserve existing visual styles as selectable options**: When introducing a new visual or animation style that replaces an existing UI element (e.g., countdown dots replacing `BubblesLine`), expose it as a selectable option in Settings (and contextual quick controls where appropriate) rather than silently removing the previous behavior.
- **Keep controls over dynamic blurred backdrops seamless**: Do not stack a flat translucent `.background(...)` box below a vertical backdrop scrim or clip synced lyrics at `weight(1f)` above the controls. Use a full-height `Box` overlay with a passive, non-interactive feathered vertical gradient scrim (measuring controls height with `onSizeChanged` so taps in the feather zone still pass through to lyrics underneath).
- **Avoid animating `LazyColumn` `contentPadding` per frame** during overlay/immersive toggles; derive `contentPadding` and scroll anchors from the measured settled controls height and animate only lightweight overlay offsets (e.g., floating action pills via `animateDpAsState`).
- **Keep user-facing strings in `app/src/main/res/values/strings.xml`** rather than hardcoding literals in new UI (matching `CONTRIBUTING.md`).
- **Keep layer boundaries strict**: UI -> ViewModel -> Repository -> data sources. Do not read `context.dataStore` directly inside composables; expose sliced, `distinctUntilChanged` flows from `UserPreferencesRepository` / ViewModels.
- **Preserve existing test helpers**: Keep `internal` logic functions tested by existing suites (such as `LyricsSheetLogicTest`) intact when refactoring composables.

## Performance & Compatibility (`minSdk = 29`)

- **Do not lower `PlaybackStateHolder.PROGRESS_TICK_MS` (`250L`)**. For 60–120 fps UI effects, run a local `withFrameNanos` clock scoped to the open screen and read its `State` strictly inside `Canvas` / `graphicsLayer` draw lambdas (or narrow `derivedStateOf` returning discrete primitives).
- **Guard platform graphics APIs**:
  - `RenderEffect.createBlurEffect`: guard with `Build.VERSION.SDK_INT >= Build.VERSION_CODES.S` (API 31+).
  - AGSL `RuntimeShader`: guard with `Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU` (API 33+) and wrap compilation in `runCatching`.
  - Respect system `Settings.Global.ANIMATOR_DURATION_SCALE` (fall back to low-motion/lite tier when `<= 0.01f`).
- **Preserve `lyricsSyncOffset` sign math**: Runtime evaluates `position + lyricsSyncOffset`. Do not flip the sign without migrating persisted offsets.

## Data, Storage & Build Outputs

- **Never call `song.id.toLong()` unguarded**; cloud streaming songs use non-numeric keys (`youtube://...`, `soundcloud://...`). Use `toLongOrNull()`.
- **Keep Room `LyricsEntity` (v26) schema backwards-compatible** so `LyricsModuleHandler` backups continue working. Store string-keyed / extended payloads in sidecar caches (`filesDir/lyrics_v2/`).
- **ABI splits are enabled** in `app/build.gradle.kts` (`arm64-v8a`, `armeabi-v7a`, `x86_64`, `x86`, plus universal). Unsplit filenames like `app-debug.apk` or `app-release.apk` are never emitted.

## Dependencies, Versions & Tests

- **Coil is v2** (`coilCompose = "2.7.0"` -> `coil.imageLoader`, `coil.request.ImageRequest`, `coil.size.Size`), not `coil3`.
- **`material-icons-extended` is already included**; import each `Icons.Rounded.*` extension explicitly.
- **Zero-dependency JVM-testable logic**: Extract parsers, motion math, and Compose fade-stop/geometry calculations into pure-Kotlin helpers so edge cases are fast to unit-test on the JVM. `testImplementation("org.json:json:20240303")` and `unitTests.isReturnDefaultValues = true` are already configured.
- **Kotlin K2 test style**: Prefer `val x = requireNotNull(expr)` instead of `assertNotNull(expr)` followed by `expr!!`.

## Legal, Licensing & Attribution

- **GPL-3.0 compliance (`CONTRIBUTING.md`)**: Never copy code from upstream PixelPlayer (proprietary as of May 2026). Declare new dependencies in `gradle/libs.versions.toml` and document them in `THIRD_PARTY_NOTICES.md`.
- **Lyrics provider obligations**: Preserve clickable in-app attribution links (`LyricsAttributionFooter`) for Unison (Unison Community License 1.0: `Lyrics from Unison` + submitter/curator link) and `lrc.red`, plus identifying `User-Agent` headers.
