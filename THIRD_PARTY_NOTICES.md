# Third-Party Notices

This file preserves the license notices required by the third-party code that
PixelTune is built on and bundles.

## PixelPlayer (MIT-licensed base)

Portions of PixelTune are based on
[PixelPlayer](https://github.com/PixelPlayerHQ/PixelPlayer) by Theo Vilardo and
PixelPlayer contributors, taken from code published under the MIT License
prior to May 12, 2026. Those portions remain licensed under the MIT License,
and the notice below is preserved as required.

### MIT License

Copyright (c) 2024-2026 Theo Vilardo and PixelPlayer contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.

Individual contributor names are listed in the upstream repository's
`THIRD_PARTY_NOTICES.md`:
<https://github.com/PixelPlayerHQ/PixelPlayer/blob/main/THIRD_PARTY_NOTICES.md>

## Bundled third-party libraries

| Library | License | Source |
|---|---|---|
| NewPipeExtractor | GPL-3.0 | <https://github.com/TeamNewPipe/NewPipeExtractor> |
| Mozilla Rhino | MPL-2.0 | <https://github.com/mozilla/rhino> |
| jsoup (via NewPipeExtractor) | MIT | <https://jsoup.org> |
| nanojson (via NewPipeExtractor) | Apache-2.0 | <https://github.com/grack/nanojson> |
| OkHttp | Apache-2.0 | <https://github.com/square/okhttp> |
| Coil | Apache-2.0 | <https://github.com/coil-kt/coil> |
| Timber | Apache-2.0 | <https://github.com/JakeWharton/timber> |
| Ktor | Apache-2.0 | <https://github.com/ktorio/ktor> |
| Google GenAI SDK | Apache-2.0 | <https://github.com/googleapis/google-genai> |
| Jetpack Compose, AndroidX, Media3, Room, Hilt, WorkManager, Glance, DataStore | Apache-2.0 | <https://developer.android.com> |
| Kotlin, Coroutines, kotlinx.serialization | Apache-2.0 | <https://github.com/JetBrains/kotlin> |
| Material Components & Icons | Apache-2.0 | <https://github.com/material-components/material-components-android> |
| TagLib (audio metadata) | LGPL-2.1 | <https://taglib.org> |
| JAudiotagger, Amplituda, vorbis-java and other audio/waveform utilities | Respective upstream open-source licenses | See each project's repository |

Where a project does not ship a copy of its license in this repository, the
linked upstream source is authoritative.

## Word-Synced Lyrics Providers & Inspirations

PixelTune's multi-provider word-by-word lyrics architecture, TTML/Lyricsfile/KRC parsers,
and animation curves draw inspiration from the following open-source projects and public
community lyrics databases:

| Project / Service | Role & Attribution | Source / Reference |
|---|---|---|
| Morphe (`morphe-patches`) | Architectural & animation design reference (provider stages, glyph masks, emphasis spring LUT, dynamic backdrop, interlude dots, depth blur) | <https://github.com/MorpheApp/morphe-patches> |
| LyricsPlus / YouLyPlus | Free multi-mirror TTML & JSON syllable-synced lyrics API | <https://lyricsplus.binimum.org> |
| Better Lyrics | Apple Music-style TTML lyrics mirror | <https://betterlyrics.org> |
| Unison | Crowdsourced TTML lyrics (Unison Community License 1.0 — in-app clickable Unison and curator links retained) | <https://github.com/better-lyrics/unison> |
| `lrc.red` | ISRC-matched word-synced TTML lyrics (in-app clickable attribution retained) | <https://lrc.red> |
| AMLL TTML DB | Community syllable-synced TTML database | <https://amll.dev> |
| SimpMusic Lyrics | YouTube-ID-indexed Enhanced LRC (`richSyncLyrics`) API | <https://github.com/maxrave-dev/SimpMusic> |
| LRCLIB | Open synced lyrics database & `Lyricsfile 1.0` format | <https://lrclib.net> |
| KuGou (opt-in Tier 2) | Optional regional word-synced KRC lyrics lookup (disabled by default) | Public API endpoint |
| `am-lyrics` | Reference for TTML syllable/duet conventions | <https://github.com/binimum/am-lyrics> |

## Trademarks

YouTube, Google, Spotify, Apple Music, SoundCloud, NetEase, Telegram and GitHub
are trademarks of their respective owners. PixelTune is an independent project
and is not affiliated with, endorsed by, or sponsored by any of them.
