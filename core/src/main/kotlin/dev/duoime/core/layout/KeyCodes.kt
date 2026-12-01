// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

/**
 * Pure-JVM keycode constants (matching Android `KeyEvent.KEYCODE_*`) and X11/Rime keysym helpers.
 */
public object KeyCodes {
    public const val KEYCODE_BACK: Int = 4
    public const val KEYCODE_DPAD_UP: Int = 19
    public const val KEYCODE_DPAD_DOWN: Int = 20
    public const val KEYCODE_DPAD_LEFT: Int = 21
    public const val KEYCODE_DPAD_RIGHT: Int = 22
    public const val KEYCODE_TAB: Int = 61
    public const val KEYCODE_SPACE: Int = 62
    public const val KEYCODE_ENTER: Int = 66
    public const val KEYCODE_DEL: Int = 67
    public const val KEYCODE_ESCAPE: Int = 111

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
}
