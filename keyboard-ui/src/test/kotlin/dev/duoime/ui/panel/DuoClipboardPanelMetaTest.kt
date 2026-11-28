// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.ui.panel

import dev.duoime.core.model.ClipboardEntry
import dev.duoime.core.model.ClipboardState
import dev.duoime.core.model.KeyAction
import dev.duoime.core.model.KeyboardPanel
import dev.duoime.core.model.QuickPin
import dev.duoime.ui.bar.DuoToolbarMeta
import dev.duoime.ui.bar.DuoToolbarState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DuoClipboardPanelMetaTest {

    @Test
    fun clearActionForSelectsRecentWhenUnpinnedExistAndAllWhenOnlyPinnedExist() {
        val empty = ClipboardState()
        assertEquals(KeyAction.ClearClipboard(includePinned = false), DuoClipboardPanelMeta.clearActionFor(empty))

        val mixed = ClipboardState(
            entries = listOf(
                ClipboardEntry(id = "p1", text = "pin", pinned = true),
                ClipboardEntry(id = "u1", text = "recent", pinned = false)
            )
        )
        assertEquals(KeyAction.ClearClipboard(includePinned = false), DuoClipboardPanelMeta.clearActionFor(mixed))

        val pinnedOnly = ClipboardState(
            entries = listOf(
                ClipboardEntry(id = "p1", text = "pin-1", pinned = true),
                ClipboardEntry(id = "p2", text = "pin-2", pinned = true)
            )
        )
        assertEquals(KeyAction.ClearClipboard(includePinned = true), DuoClipboardPanelMeta.clearActionFor(pinnedOnly))
    }

    @Test
    fun formatPreviewCollapsesNewlinesAndTrimsOuterWhitespace() {
        assertEquals("hello  world", DuoClipboardPanelMeta.formatPreview("  hello\r\nworld \n "))
        assertEquals("line1 line2", DuoClipboardPanelMeta.formatPreview("line1\nline2"))
        assertEquals("plain", DuoClipboardPanelMeta.formatPreview("plain"))
    }

    @Test
    fun toolbarMetaGatesClipboardPinByCanUseClipboardAndDrawerState() {
        val pins = listOf(QuickPin.SCHEME_SWITCH, QuickPin.CLIPBOARD, QuickPin.SWAP_SCREEN)
        val openClipboardAction = KeyAction.OpenPanel(KeyboardPanel.CLIPBOARD)

        val enabledActions = DuoToolbarMeta.visibleActions(
            DuoToolbarState(pins = pins, canUseClipboard = true, drawerOpen = false)
        )
        assertTrue(KeyAction.PasteLatestClipboard in enabledActions)
        assertTrue(openClipboardAction in enabledActions)

        val disabledActions = DuoToolbarMeta.visibleActions(
            DuoToolbarState(pins = pins, canUseClipboard = false, drawerOpen = false)
        )
        assertFalse(KeyAction.PasteLatestClipboard in disabledActions)
        assertFalse(openClipboardAction in disabledActions)

        val drawerOpenActions = DuoToolbarMeta.visibleActions(
            DuoToolbarState(pins = pins, canUseClipboard = true, drawerOpen = true)
        )
        assertFalse(KeyAction.PasteLatestClipboard in drawerOpenActions)
        assertFalse(openClipboardAction in drawerOpenActions)
    }
}
