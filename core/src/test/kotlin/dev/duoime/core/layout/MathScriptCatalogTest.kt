// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 DuoIME Contributors
package dev.duoime.core.layout

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MathScriptCatalogTest {

    @Test
    fun mapsAllDigitsOperatorsAndStandardUnicodeSuperscriptsAndSubscripts() {
        assertEquals("⁰¹²³⁴⁵⁶⁷⁸⁹", MathScriptCatalog.toSuperscript("0123456789"))
        assertEquals("⁺⁻⁼⁽⁾", MathScriptCatalog.toSuperscript("+-=()"))
        assertEquals("ᵃᵇᶜᵈᵉᶠᵍʰⁱʲᵏˡᵐⁿᵒᵖʳˢᵗᵘᵛʷˣʸᶻ", MathScriptCatalog.toSuperscript("abcdefghijklmnoprstuvwxyz"))
        assertEquals("ᴬᴮᴰᴱᴳᴴᴵᴶᴷᴸᴹᴺᴼᴾᴿᵀᵁⱽᵂ", MathScriptCatalog.toSuperscript("ABDEGHIJKLMNOPRTUVW"))
        assertNull(MathScriptCatalog.superscriptCharOf('q'))
        assertNull(MathScriptCatalog.superscriptCharOf('C'))

        assertEquals("₀₁₂₃₄₅₆₇₈₉", MathScriptCatalog.toSubscript("0123456789"))
        assertEquals("₊₋₌₍₎", MathScriptCatalog.toSubscript("+-=()"))
        assertEquals("ₐₑₕᵢⱼₖₗₘₙₒₚᵣₛₜᵤᵥₓ", MathScriptCatalog.toSubscript("aehijklmnoprstuvx"))
        for (missing in listOf('b', 'c', 'd', 'y', 'z', 'q', 'A')) {
            assertNull("Expected null subscript for '$missing'", MathScriptCatalog.subscriptCharOf(missing))
        }
    }

    @Test
    fun convertsMultiCharExpressionsAndRejectsEmptyOrPartiallyUnmappedInput() {
        assertEquals("ⁿ⁺¹", MathScriptCatalog.toSuperscript("n+1"))
        assertEquals("⁽ⁿ⁺¹⁾", MathScriptCatalog.toSuperscript("(n+1)"))
        assertEquals("⁻¹", MathScriptCatalog.toSuperscript("-1"))
        assertEquals("ₙ₊₁", MathScriptCatalog.toSubscript("n+1"))
        assertEquals("₁₀", MathScriptCatalog.toSubscript("10"))

        assertNull(MathScriptCatalog.toSuperscript(""))
        assertNull(MathScriptCatalog.toSubscript(""))
        assertNull(MathScriptCatalog.toSuperscript("a q"))
        assertNull(MathScriptCatalog.toSubscript("ab"))
        assertNull(MathScriptCatalog.toSubscript("x_1"))
    }
}
