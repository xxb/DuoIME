// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import dev.duoime.core.model.SymbolTabId

private val emojiSmileys = listOf(
    "😀", "😃", "😄", "😁", "😆", "😅",
    "🤣", "😂", "🙂", "🙃", "😉", "😊",
    "😇", "🥰", "😍", "🤩", "😘", "😗",
    "😚", "😙", "😋", "😛", "😜", "🤪",
    "😝", "🤑", "🤗", "🤭", "🤫", "🤔",
    "🤐", "🤨", "😐", "😑", "😶", "😏",
    "😒", "🙄", "😬", "😌", "😔", "😪",
    "🤤", "😴", "😷", "🤒", "🤕", "🤢",
    "🤮", "🤧", "🥵", "🥶", "🥴", "😵",
    "🤯", "🤠", "🥳", "😎", "🤓", "🧐",
    "😕", "😟", "🙁", "😮", "😯", "😲",
    "😳", "🥺", "😦", "😧", "😨", "😰",
    "😥", "😢", "😭", "😱", "😖", "😣",
    "😞", "😓", "😩", "😫", "🥱", "😤",
    "😡", "😠", "🤬", "😈", "👿", "💀",
    "🤡", "👻", "👽", "🤖", "💩", "🙈"
)

private val emojiGestures = listOf(
    "👍", "👎", "👌", "✌️", "🤞", "🤟",
    "🤘", "🤙", "👈", "👉", "👆", "👇",
    "☝️", "✋", "🤚", "🖐️", "🖖", "👋",
    "👏", "🙌", "👐", "🤲", "🤝", "🙏",
    "✍️", "💪", "👀", "👁️", "👂", "👃",
    "🧠", "🫀", "🗣️", "👤", "👥", "🫂",
    "🙋", "🙆", "🙅", "🤷", "🤦", "🙇"
)

private val emojiHearts = listOf(
    "❤️", "🧡", "💛", "💚", "💙", "💜",
    "🖤", "🤍", "🤎", "💔", "❣️", "💕",
    "💞", "💓", "💗", "💖", "💘", "💝",
    "💟", "💌", "💋", "💯", "💢", "💥",
    "💫", "💦", "💨", "💬", "💭", "💤",
    "🔥", "✨", "🌟", "⭐", "🎉", "🎊",
    "🎈", "🎁", "🏆", "🥇", "🎵", "🎶"
)

private val emojiNature = listOf(
    "🐶", "🐱", "🐭", "🐹", "🐰", "🦊",
    "🐻", "🐼", "🐨", "🐯", "🦁", "🐮",
    "🐷", "🐸", "🐵", "🐔", "🐧", "🐦",
    "🦆", "🦅", "🦉", "🐺", "🐴", "🦄",
    "🐝", "🦋", "🐢", "🐍", "🐳", "🐬",
    "🐟", "🦈", "🐙", "🌸", "🌹", "🌻",
    "🌷", "🌺", "🍀", "🌿", "🍁", "🌲",
    "☀️", "🌙", "☁️", "🌧️", "⛈️", "🌈"
)

private val emojiFood = listOf(
    "🍎", "🍊", "🍋", "🍌", "🍉", "🍇",
    "🍓", "🍑", "🍒", "🍍", "🥭", "🥝",
    "🍅", "🥑", "🥦", "🌽", "🥕", "🍚",
    "🍜", "🍝", "🍣", "🍱", "🥟", "🍔",
    "🍟", "🍕", "🌭", "🥪", "🌮", "🍳",
    "🍰", "🎂", "🧁", "🍩", "🍪", "🍫",
    "🍦", "☕", "🍵", "🧋", "🍺", "🍻"
)

private val emojiActivities = listOf(
    "📱", "💻", "⌨️", "🖥️", "📷", "🎧",
    "🎮", "🎯", "🎲", "⚽", "🏀", "🏓",
    "📚", "📖", "📝", "✏️", "📌", "📎",
    "🔑", "🔒", "🔓", "💡", "🔦", "🔋",
    "⏰", "📅", "💰", "💳", "💎", "🛒",
    "🚗", "🚌", "🚄", "✈️", "🚀", "🏠",
    "🏢", "🏫", "🏥", "🌍", "🧭", "⛱️"
)

private val emojiSymbols = listOf(
    "✅", "❌", "⭕", "❗", "❓", "‼️",
    "⁉️", "⚠️", "🚫", "♻️", "✔️", "✖️",
    "➕", "➖", "➗", "♾️", "🔔", "🔕",
    "📢", "🔇", "🔊", "🔴", "🟠", "🟡",
    "🟢", "🔵", "🟣", "⚫", "⚪", "🚩",
    "➡️", "⬅️", "⬆️", "⬇️", "🔄", "🆕"
)

private val kaomojiHappy = listOf(
    "^_^", "^o^", "^w^", ">_<",
    "(^_^)", "(^▽^)", "(￣▽￣)", "(´▽｀)",
    "(≧▽≦)", "(＾▽＾)", "(o^▽^o)", "(*≧▽≦)b",
    "ヽ(^o^)ノ", "(*^▽^*)", "(*≧ω≦)", "\\(^o^)/",
    "☆*:.｡.o(≧▽≦)o.｡.:*☆"
)

private val kaomojiCute = listOf(
    "(｡･ω･｡)", "(=^･ω･^=)", "(*/ω＼*)", "(*/▽＼*)",
    "(づ￣ ³￣)づ", "(っ´▽`)っ", "(>ω<)", "(´,,•ω•,,)",
    "(・ω・)", "(☆▽☆)", "o(*￣▽￣*)ブ", "(♡˙︶˙♡)",
    "(｡♥‿♥｡)", "(つ≧▽≦)つ", "ʕ•ᴥ•ʔ", "(´･ω･`)",
    "ヾ(≧▽≦*)o", "(*≧∀≦*)"
)

private val kaomojiSad = listOf(
    "QAQ", "T_T", "TAT", "QwQ",
    "(T_T)", "(;_;)", "(╥_╥)", "(>_<)",
    "(´;ω;`)", "(；д；)", "(；′⌒`)", "(｡>_<｡)",
    "o(╥﹏╥)o", "(つд⊂)", "Orz", "orz",
    "_(┐「ε:)_", "(:з」∠)_"
)

private val kaomojiSpeechless = listOf(
    "-_-", "=_=", "._.", "o_O",
    "O_O", "XD", "x_x", "(ー_ー)",
    "(￣_￣)", "(￣ー￣)", "(-_-;)", "(；一_一)",
    "(¬_¬)", "(°_°)", "(・_・;)", "(⊙_⊙)",
    "→_→", "←_←"
)

private val kaomojiAngry = listOf(
    "(`皿´)", "(╬￣皿￣)", "(＞﹏＜)", "(￣^￣)",
    "(｀・ω・´)", "(*｀へ´*)", "(╯°□°）╯︵ ┻━┻",
    "(ノ°Д°)ノ彡┻━┻", "┻━┻ ︵ヽ(`Д´)ﾉ︵ ┻━┻",
    "┬─┬ノ( º _ ºノ)", "(#`Д´)ﾉ", "ヽ( `д´*)ノ",
    "(ノ=Д=)ノ┻━┻", "(╬ﾟдﾟ)"
)

private val kaomojiAction = listOf(
    "¯\\_(ツ)_/¯", "╮(￣▽￣)╭", "╮(╯▽╰)╭", "( ´_ゝ`)",
    "( ﾟ∀ﾟ)o彡ﾟ", "ε=ε=ε=┏(゜ロ゜;)┛", "(=ﾟωﾟ)ﾉ",
    "( ^_^)／", "ヾ(￣▽￣)Bye~", "(￣▽￣)ノ",
    "( ˘▽˘)っ♨", "( ^-^)旦", "♪(´ε｀ )",
    "♪(･ω･)ﾉ", "＼(^o^)／", "(っ´∀`)っ",
    "o(*￣︶￣*)o", "(*￣з￣)"
)

private val curatedEmojiSections: List<SymbolSection> = listOf(
    SymbolSection(SymbolSectionKind.EMOJI_SMILEYS, SymbolTilePlacement.CENTER, emojiSmileys),
    SymbolSection(SymbolSectionKind.EMOJI_GESTURES, SymbolTilePlacement.CENTER, emojiGestures),
    SymbolSection(SymbolSectionKind.EMOJI_HEARTS, SymbolTilePlacement.CENTER, emojiHearts),
    SymbolSection(SymbolSectionKind.EMOJI_NATURE, SymbolTilePlacement.CENTER, emojiNature),
    SymbolSection(SymbolSectionKind.EMOJI_FOOD, SymbolTilePlacement.CENTER, emojiFood),
    SymbolSection(SymbolSectionKind.EMOJI_ACTIVITIES, SymbolTilePlacement.CENTER, emojiActivities),
    SymbolSection(SymbolSectionKind.EMOJI_SYMBOLS, SymbolTilePlacement.CENTER, emojiSymbols)
)

private val curatedKaomojiSections: List<SymbolSection> = listOf(
    SymbolSection(SymbolSectionKind.KAOMOJI_HAPPY, SymbolTilePlacement.CENTER, kaomojiHappy),
    SymbolSection(SymbolSectionKind.KAOMOJI_CUTE, SymbolTilePlacement.CENTER, kaomojiCute),
    SymbolSection(SymbolSectionKind.KAOMOJI_SAD, SymbolTilePlacement.CENTER, kaomojiSad),
    SymbolSection(SymbolSectionKind.KAOMOJI_SPEECHLESS, SymbolTilePlacement.CENTER, kaomojiSpeechless),
    SymbolSection(SymbolSectionKind.KAOMOJI_ANGRY, SymbolTilePlacement.CENTER, kaomojiAngry),
    SymbolSection(SymbolSectionKind.KAOMOJI_ACTION, SymbolTilePlacement.CENTER, kaomojiAction)
)

private fun measureKaomojiVisualWidth(text: String): Int {
    var width = 0
    var i = 0
    while (i < text.length) {
        val ch = text[i]
        width += if (isWideKaomojiChar(ch)) 2 else 1
        i++
    }
    return width
}

private fun isWideKaomojiChar(ch: Char): Boolean {
    val code = ch.code
    return code in 0x2500..0x27BF ||
        code in 0x3000..0x30FF ||
        code in 0x4E00..0x9FFF ||
        code in 0xFE30..0xFE4F ||
        code in 0xFF00..0xFF60 ||
        code in 0xFFE0..0xFFE6
}

/**
 * Pure-JVM catalog of curated Emoji and BMP-safe Kaomoji tiles, MRU recent list helpers, and
 * adaptive grid span calculation for `DuoSymbolPanel`.
 */
public object ExpressiveCatalog {
    public const val MAX_RECENT_EMOJIS: Int = 24
    public const val MAX_RECENT_KAOMOJI: Int = 18

    public val emojiSections: List<SymbolSection> = curatedEmojiSections
    public val kaomojiSections: List<SymbolSection> = curatedKaomojiSections
    public val allEmojis: List<String> = emojiSections.flatMap { it.symbols }
    public val allKaomoji: List<String> = kaomojiSections.flatMap { it.symbols }

    private val knownEmojiSet: Set<String> = allEmojis.toHashSet()
    private val knownKaomojiSet: Set<String> = allKaomoji.toHashSet()

    public fun isKnownEmoji(text: String): Boolean = text in knownEmojiSet

    public fun isKnownKaomoji(text: String): Boolean = text in knownKaomojiSet

    public fun sanitizeRecentExpressive(
        items: List<String>,
        maxEntries: Int,
        isAllowed: (String) -> Boolean
    ): List<String> {
        val safeMax = maxEntries.coerceAtLeast(0)
        if (safeMax == 0 || items.isEmpty()) return emptyList()
        val seen = LinkedHashSet<String>(minOf(items.size, safeMax))
        for (item in items) {
            if (isAllowed(item) && seen.add(item) && seen.size >= safeMax) {
                break
            }
        }
        return seen.toList()
    }

    public fun recordRecentExpressive(
        existing: List<String>,
        item: String,
        maxEntries: Int,
        isAllowed: (String) -> Boolean
    ): List<String> {
        val safeMax = maxEntries.coerceAtLeast(0)
        if (safeMax == 0 || !isAllowed(item)) {
            return sanitizeRecentExpressive(existing, safeMax, isAllowed)
        }
        val out = ArrayList<String>(safeMax)
        out.add(item)
        for (entry in existing) {
            if (entry != item && isAllowed(entry) && entry !in out) {
                out.add(entry)
                if (out.size >= safeMax) break
            }
        }
        return out
    }

    public fun resolveSymbolTileSpan(tab: SymbolTabId, symbol: String, columns: Int = 6): Int {
        val safeColumns = columns.coerceAtLeast(1)
        if (tab != SymbolTabId.KAOMOJI) return 1
        val visualWidth = measureKaomojiVisualWidth(symbol)
        val desired = when {
            safeColumns >= 6 && visualWidth <= 11 -> 2
            safeColumns >= 6 && visualWidth <= 20 -> 3
            visualWidth <= 11 -> 1
            else -> safeColumns
        }
        return desired.coerceIn(1, safeColumns)
    }
}
