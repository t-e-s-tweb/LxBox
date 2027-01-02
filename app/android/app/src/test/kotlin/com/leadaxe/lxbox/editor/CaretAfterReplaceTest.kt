package com.leadaxe.lxbox.editor

import org.junit.Assert.assertEquals
import org.junit.Test

/// Курсор нативного редактора, когда текст поля записан из приложения.
class CaretAfterReplaceTest {
    private val old = """{"tag": "a", "port": 443}"""

    @Test
    fun sameTextKeepsCaret() {
        for (i in 0..old.length) assertEquals(i, caretAfterReplace(old, old, i))
    }

    @Test
    fun caretBeforeAndAfterTheChange() {
        val new = """{"tag": "longer", "port": 443}"""
        assertEquals(3, caretAfterReplace(old, new, 3))
        val port = old.indexOf("443")
        assertEquals(new.indexOf("443"), caretAfterReplace(old, new, port))
        assertEquals(new.length, caretAfterReplace(old, new, old.length))
    }

    @Test
    fun caretInsideTheChangeGoesToItsStart() {
        assertEquals(1, caretAfterReplace("abcde", "aXe", 3))
    }

    @Test
    fun repeatedCharactersAreNotCountedTwice() {
        // Общие начало и конец перекрываются: «aa» внутри «aaa».
        assertEquals(2, caretAfterReplace("aaa", "aa", 3))
        assertEquals(0, caretAfterReplace("abc", "", 2))
    }
}
