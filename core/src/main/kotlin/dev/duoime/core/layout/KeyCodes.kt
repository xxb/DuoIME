// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

/**
 * Pure-JVM keycode constants (matching Android `KeyEvent.KEYCODE_*`) and X11/Rime keysym helpers.
 */
public object KeyCodes {
    public const val KEYCODE_BACK: Int = 4
    public const val KEYCODE_0: Int = 7
    public const val KEYCODE_1: Int = 8
    public const val KEYCODE_2: Int = 9
    public const val KEYCODE_3: Int = 10
    public const val KEYCODE_4: Int = 11
    public const val KEYCODE_5: Int = 12
    public const val KEYCODE_6: Int = 13
    public const val KEYCODE_7: Int = 14
    public const val KEYCODE_8: Int = 15
    public const val KEYCODE_9: Int = 16
    public const val KEYCODE_STAR: Int = 17
    public const val KEYCODE_POUND: Int = 18
    public const val KEYCODE_DPAD_UP: Int = 19
    public const val KEYCODE_DPAD_DOWN: Int = 20
    public const val KEYCODE_DPAD_LEFT: Int = 21
    public const val KEYCODE_DPAD_RIGHT: Int = 22
    public const val KEYCODE_DPAD_CENTER: Int = 23
    public const val KEYCODE_A: Int = 29
    public const val KEYCODE_B: Int = 30
    public const val KEYCODE_C: Int = 31
    public const val KEYCODE_D: Int = 32
    public const val KEYCODE_E: Int = 33
    public const val KEYCODE_F: Int = 34
    public const val KEYCODE_G: Int = 35
    public const val KEYCODE_H: Int = 36
    public const val KEYCODE_I: Int = 37
    public const val KEYCODE_J: Int = 38
    public const val KEYCODE_K: Int = 39
    public const val KEYCODE_L: Int = 40
    public const val KEYCODE_M: Int = 41
    public const val KEYCODE_N: Int = 42
    public const val KEYCODE_O: Int = 43
    public const val KEYCODE_P: Int = 44
    public const val KEYCODE_Q: Int = 45
    public const val KEYCODE_R: Int = 46
    public const val KEYCODE_S: Int = 47
    public const val KEYCODE_T: Int = 48
    public const val KEYCODE_U: Int = 49
    public const val KEYCODE_V: Int = 50
    public const val KEYCODE_W: Int = 51
    public const val KEYCODE_X: Int = 52
    public const val KEYCODE_Y: Int = 53
    public const val KEYCODE_Z: Int = 54
    public const val KEYCODE_COMMA: Int = 55
    public const val KEYCODE_PERIOD: Int = 56
    public const val KEYCODE_TAB: Int = 61
    public const val KEYCODE_SPACE: Int = 62
    public const val KEYCODE_ENTER: Int = 66
    public const val KEYCODE_DEL: Int = 67
    public const val KEYCODE_GRAVE: Int = 68
    public const val KEYCODE_MINUS: Int = 69
    public const val KEYCODE_EQUALS: Int = 70
    public const val KEYCODE_LEFT_BRACKET: Int = 71
    public const val KEYCODE_RIGHT_BRACKET: Int = 72
    public const val KEYCODE_BACKSLASH: Int = 73
    public const val KEYCODE_SEMICOLON: Int = 74
    public const val KEYCODE_APOSTROPHE: Int = 75
    public const val KEYCODE_SLASH: Int = 76
    public const val KEYCODE_AT: Int = 77
    public const val KEYCODE_PLUS: Int = 81
    public const val KEYCODE_PAGE_UP: Int = 92
    public const val KEYCODE_PAGE_DOWN: Int = 93
    public const val KEYCODE_BUTTON_A: Int = 96
    public const val KEYCODE_BUTTON_B: Int = 97
    public const val KEYCODE_BUTTON_X: Int = 99
    public const val KEYCODE_BUTTON_Y: Int = 100
    public const val KEYCODE_BUTTON_L1: Int = 102
    public const val KEYCODE_BUTTON_R1: Int = 103
    public const val KEYCODE_BUTTON_L2: Int = 104
    public const val KEYCODE_BUTTON_R2: Int = 105
    public const val KEYCODE_ESCAPE: Int = 111
    public const val KEYCODE_MOVE_HOME: Int = 122
    public const val KEYCODE_MOVE_END: Int = 123
    public const val KEYCODE_NUMPAD_ENTER: Int = 160

    /** Mirrored Android `KeyEvent.META_*_ON` modifier bit flags. */
    public const val META_SHIFT_ON: Int = 1
    public const val META_ALT_ON: Int = 2
    public const val META_CTRL_ON: Int = 4096
    public const val META_META_ON: Int = 65536

    public const val KEYSYM_NO_SYMBOL: Int = 0
    public const val KEYSYM_SPACE: Int = 0x0020
    public const val KEYSYM_APOSTROPHE: Int = 0x0027
    public const val KEYSYM_BACKSPACE: Int = 0xff08
    public const val KEYSYM_TAB: Int = 0xff09
    public const val KEYSYM_RETURN: Int = 0xff0d
    public const val KEYSYM_ESCAPE: Int = 0xff1b

    /** Mirrored X11 / librime key event modifier and release mask bits. */
    public const val MASK_SHIFT: Int = 1
    public const val MASK_LOCK: Int = 1 shl 1
    public const val MASK_CONTROL: Int = 1 shl 2
    public const val MASK_ALT: Int = 1 shl 3
    public const val MASK_SUPER: Int = 1 shl 26
    public const val MASK_RELEASE: Int = 1 shl 30

    private const val ASCII_MIN: Int = 0x20
    private const val ASCII_MAX: Int = 0x7e
    private const val LATIN1_MIN: Int = 0x00a0
    private const val LATIN1_MAX: Int = 0x00ff
    private const val UNICODE_KEYSYM_OFFSET: Int = 0x0100_0000
    private const val MAX_BMP_CHAR: Int = 0xffff

    private val asciiPunctuationMap: Map<Char, Pair<Int, Int>> = mapOf(
        '`' to (KEYCODE_GRAVE to 0),
        '-' to (KEYCODE_MINUS to 0),
        '=' to (KEYCODE_EQUALS to 0),
        '[' to (KEYCODE_LEFT_BRACKET to 0),
        ']' to (KEYCODE_RIGHT_BRACKET to 0),
        '\\' to (KEYCODE_BACKSLASH to 0),
        ';' to (KEYCODE_SEMICOLON to 0),
        '\'' to (KEYCODE_APOSTROPHE to 0),
        ',' to (KEYCODE_COMMA to 0),
        '.' to (KEYCODE_PERIOD to 0),
        '/' to (KEYCODE_SLASH to 0),
        '~' to (KEYCODE_GRAVE to META_SHIFT_ON),
        '!' to (KEYCODE_1 to META_SHIFT_ON),
        '@' to (KEYCODE_2 to META_SHIFT_ON),
        '#' to (KEYCODE_3 to META_SHIFT_ON),
        '$' to (KEYCODE_4 to META_SHIFT_ON),
        '%' to (KEYCODE_5 to META_SHIFT_ON),
        '^' to (KEYCODE_6 to META_SHIFT_ON),
        '&' to (KEYCODE_7 to META_SHIFT_ON),
        '*' to (KEYCODE_8 to META_SHIFT_ON),
        '(' to (KEYCODE_9 to META_SHIFT_ON),
        ')' to (KEYCODE_0 to META_SHIFT_ON),
        '_' to (KEYCODE_MINUS to META_SHIFT_ON),
        '+' to (KEYCODE_EQUALS to META_SHIFT_ON),
        '{' to (KEYCODE_LEFT_BRACKET to META_SHIFT_ON),
        '}' to (KEYCODE_RIGHT_BRACKET to META_SHIFT_ON),
        '|' to (KEYCODE_BACKSLASH to META_SHIFT_ON),
        ':' to (KEYCODE_SEMICOLON to META_SHIFT_ON),
        '"' to (KEYCODE_APOSTROPHE to META_SHIFT_ON),
        '<' to (KEYCODE_COMMA to META_SHIFT_ON),
        '>' to (KEYCODE_PERIOD to META_SHIFT_ON),
        '?' to (KEYCODE_SLASH to META_SHIFT_ON)
    )

    /**
     * Converts a character to its X11 / librime keysym value.
     * Printable ASCII (`0x20..0x7E`) and X11 Latin-1 (`0xA0..0xFF`) pass through directly;
     * `'\u0000'` maps safely to [KEYSYM_NO_SYMBOL]; other Unicode BMP chars use `0x01000000 | code`.
     */
    public fun keysymForChar(ch: Char): Int {
        val code = ch.code
        return when {
            code == 0 -> KEYSYM_NO_SYMBOL
            code in ASCII_MIN..ASCII_MAX || code in LATIN1_MIN..LATIN1_MAX -> code
            ch == '\n' || ch == '\r' -> KEYSYM_RETURN
            ch == '\t' -> KEYSYM_TAB
            ch == '\b' -> KEYSYM_BACKSPACE
            else -> UNICODE_KEYSYM_OFFSET or code
        }
    }

    /**
     * Converts a printable ASCII, X11 Latin-1 (`0xA0..0xFF`), or Unicode BMP keysym back to a
     * [Char], or `null` for non-character / invalid / NUL keysyms.
     */
    public fun charForKeysym(keysym: Int): Char? = when {
        keysym in ASCII_MIN..ASCII_MAX || keysym in LATIN1_MIN..LATIN1_MAX -> keysym.toChar()
        keysym > UNICODE_KEYSYM_OFFSET && (keysym - UNICODE_KEYSYM_OFFSET) <= MAX_BMP_CHAR ->
            (keysym - UNICODE_KEYSYM_OFFSET).toChar()
        else -> null
    }

    /**
     * Converts a standard ASCII character to an Android `(keyCode, impliedMetaState)` pair
     * matching US-QWERTY `KeyEvent` mappings, or `null` for non-ASCII characters.
     */
    public fun androidKeyCodeForChar(ch: Char): Pair<Int, Int>? = when (ch) {
        in 'a'..'z' -> (KEYCODE_A + (ch - 'a')) to 0
        in 'A'..'Z' -> (KEYCODE_A + (ch - 'A')) to META_SHIFT_ON
        in '0'..'9' -> (KEYCODE_0 + (ch - '0')) to 0
        ' ' -> KEYCODE_SPACE to 0
        '\n', '\r' -> KEYCODE_ENTER to 0
        '\t' -> KEYCODE_TAB to 0
        '\b' -> KEYCODE_DEL to 0
        else -> asciiPunctuationMap[ch]
    }

    /**
     * Converts an X11 / librime [keysym] to an Android `(keyCode, impliedMetaState)` pair,
     * or `null` when the keysym has no direct Android keycode mapping.
     */
    public fun androidKeyCodeForKeysym(keysym: Int): Pair<Int, Int>? = when (keysym) {
        KEYSYM_SPACE -> KEYCODE_SPACE to 0
        KEYSYM_BACKSPACE -> KEYCODE_DEL to 0
        KEYSYM_TAB -> KEYCODE_TAB to 0
        KEYSYM_RETURN -> KEYCODE_ENTER to 0
        KEYSYM_ESCAPE -> KEYCODE_ESCAPE to 0
        else -> charForKeysym(keysym)?.let(::androidKeyCodeForChar)
    }

    /**
     * Converts X11 / librime modifier [mask] bits (`MASK_SHIFT`, `MASK_CONTROL`, `MASK_ALT`,
     * `MASK_SUPER`) into the corresponding Android `KeyEvent.META_*_ON` bitmask.
     */
    public fun x11MaskToAndroidMetaState(mask: Int): Int {
        var meta = 0
        if ((mask and MASK_SHIFT) != 0) meta = meta or META_SHIFT_ON
        if ((mask and MASK_CONTROL) != 0) meta = meta or META_CTRL_ON
        if ((mask and MASK_ALT) != 0) meta = meta or META_ALT_ON
        if ((mask and MASK_SUPER) != 0) meta = meta or META_META_ON
        return meta
    }
}
