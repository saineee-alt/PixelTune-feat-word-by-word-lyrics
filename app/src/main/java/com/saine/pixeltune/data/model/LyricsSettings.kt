package com.saine.pixeltune.data.model

import androidx.compose.runtime.Immutable

/**
 * Visual fidelity preset for the lyrics screen.
 */
enum class LyricsVisualTier(val displayName: String, val description: String) {
    EXPRESSIVE(
        displayName = "Expressive",
        description = "Live swirling backdrop, aurora sheen, depth blur, strong wave scroll, glow, lift, and word sweep."
    ),
    BALANCED(
        displayName = "Balanced",
        description = "Calm tinted album-art backdrop, clean word sweep, gentle lift, and soft wave without blur or glow."
    ),
    LITE(
        displayName = "Lite",
        description = "Static gradient and instant crisp highlights for older devices or reduced motion."
    );

    companion object {
        fun fromName(name: String?): LyricsVisualTier =
            entries.find { it.name.equals(name, ignoreCase = true) } ?: EXPRESSIVE
    }
}

/**
 * How the active word or syllable illuminates as it is sung.
 */
enum class WordSweepStyle(val displayName: String, val description: String) {
    SMOOTH("Smooth Sweep", "Apple Music-style soft wide feathered wipe with gentle lift and trailing aura (word-synced lyrics)."),
    SHARP("Sharp Sweep", "Razor-crisp linear karaoke wipe with high contrast and no glow or lift (word-synced lyrics)."),
    KARAOKE("Karaoke Pop", "Lights the whole word instantly with a snappy buoyant pop (word-synced lyrics).");

    companion object {
        fun fromName(name: String?): WordSweepStyle =
            entries.find { it.name.equals(name, ignoreCase = true) } ?: SMOOTH
    }
}

/**
 * Visual indicator shown during long instrumental intros and interludes.
 */
enum class InstrumentalInterludeStyle(val displayName: String, val description: String) {
    DOTS("Countdown Dots", "Three Apple Music-style dots that breathe and fill sequentially."),
    BUBBLES("Musical Bubbles", "Floating bubbles that morph into musical notes."),
    NONE("Hidden", "Leave instrumental breaks blank for a minimal layout.");

    companion object {
        fun fromName(name: String?): InstrumentalInterludeStyle =
            entries.find { it.name.equals(name, ignoreCase = true) } ?: DOTS
    }
}

/**
 * Metadata descriptor for a configurable online lyrics provider.
 */
@Immutable
data class LyricsProviderInfo(
    val id: String,
    val displayName: String,
    val subtitle: String,
    val isTier2: Boolean = false
)

object LyricsProviderIds {
    const val LYRICS_PLUS = "lyricsplus"
    const val LRC_RED = "lrcred"
    const val UNISON = "unison"
    const val BETTER_LYRICS = "blyrics"
    const val AMLL = "amll"
    const val SIMP_MUSIC = "simpmusic"
    const val LRCLIB = "lrclib"
    const val KUGOU = "kugou"

    val TIER_1_ALL: List<LyricsProviderInfo> = listOf(
        LyricsProviderInfo(
            id = LYRICS_PLUS,
            displayName = "LyricsPlus",
            subtitle = "Apple Music-style syllable & word TTML (3-mirror failover)"
        ),
        LyricsProviderInfo(
            id = LRC_RED,
            displayName = "lrc.red",
            subtitle = "ISRC-matched word-synced TTML with duets & credits"
        ),
        LyricsProviderInfo(
            id = UNISON,
            displayName = "Unison",
            subtitle = "Crowdsourced Better Lyrics TTML (fast YouTube ID lookup)"
        ),
        LyricsProviderInfo(
            id = BETTER_LYRICS,
            displayName = "Better Lyrics",
            subtitle = "Backup Apple Music TTML mirror"
        ),
        LyricsProviderInfo(
            id = AMLL,
            displayName = "AMLL TTML DB",
            subtitle = "Community syllable-synced TTML (great for J-Pop, K-Pop & pop)"
        ),
        LyricsProviderInfo(
            id = SIMP_MUSIC,
            displayName = "SimpMusic",
            subtitle = "Word-synced Enhanced LRC keyed by YouTube ID"
        ),
        LyricsProviderInfo(
            id = LRCLIB,
            displayName = "LRCLIB",
            subtitle = "Open database with line-sync & Lyricsfile word-sync"
        )
    )

    val TIER_2_ALL: List<LyricsProviderInfo> = listOf(
        LyricsProviderInfo(
            id = KUGOU,
            displayName = "KuGou (KRC)",
            subtitle = "Regional word-synced karaoke catalog (opt-in)",
            isTier2 = true
        )
    )

    val ALL: List<LyricsProviderInfo> = TIER_1_ALL + TIER_2_ALL

    val DEFAULT_ORDER_CSV: String =
        TIER_1_ALL.joinToString(",") { it.id } + "," + TIER_2_ALL.joinToString(",") { "-${it.id}" }

    fun parseOrder(csv: String?): List<Pair<String, Boolean>> {
        val knownIds = ALL.map { it.id }.toSet()
        val seen = LinkedHashSet<String>()
        val result = mutableListOf<Pair<String, Boolean>>()
        val raw = if (csv.isNullOrBlank()) DEFAULT_ORDER_CSV else csv
        raw.split(",").forEach { token ->
            val trimmed = token.trim()
            if (trimmed.isEmpty()) return@forEach
            val enabled = !trimmed.startsWith("-")
            val id = if (enabled) trimmed else trimmed.removePrefix("-").trim()
            if (id in knownIds && seen.add(id)) {
                result.add(id to enabled)
            }
        }
        // Append any newly introduced providers not yet present in stored preferences.
        ALL.forEach { info ->
            if (seen.add(info.id)) {
                result.add(info.id to !info.isTier2)
            }
        }
        return result
    }

    fun encodeOrder(entries: List<Pair<String, Boolean>>): String =
        entries.joinToString(",") { (id, enabled) -> if (enabled) id else "-$id" }
}

/**
 * Aggregated visual & behavior configuration consumed by [LyricsSheet].
 */
@Immutable
data class LyricsDisplaySettings(
    val visualTier: LyricsVisualTier = LyricsVisualTier.EXPRESSIVE,
    val wordSweepStyle: WordSweepStyle = WordSweepStyle.SMOOTH,
    val interludeStyle: InstrumentalInterludeStyle = InstrumentalInterludeStyle.DOTS,
    val dynamicBackgroundEnabled: Boolean = true,
    val blurEffectEnabled: Boolean = true,
    val showTranslation: Boolean = true,
    val showRomanization: Boolean = false,
    val showDuetAlignment: Boolean = true,
    val preferWordSync: Boolean = true
)
