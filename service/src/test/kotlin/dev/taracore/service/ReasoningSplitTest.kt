// Tara Core -- tests for reasoning/answer splitting.
// Copyright 2026 WeberQ Global Pvt. Ltd. Licensed under the Apache License 2.0.
package dev.taracore.service

import dev.taracore.service.chat.ReasoningSplit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReasoningSplitTest {

    @Test
    fun `plain reply is untouched`() {
        val parts = ReasoningSplit.of("Red, blue, green.")
        assertEquals("", parts.reasoning)
        assertEquals("Red, blue, green.", parts.answer)
        assertFalse(parts.thinking)
    }

    @Test
    fun `empty think block is removed`() {
        // Exactly what Qwen3.5 emits for "Name three colours", and what used to
        // appear verbatim at the top of the first reply a new user ever saw.
        val parts = ReasoningSplit.of("<think>\n\n</think>\n\n1. Red\n2. Blue\n3. Green")
        assertEquals("", parts.reasoning)
        assertEquals("1. Red\n2. Blue\n3. Green", parts.answer)
        assertFalse(parts.thinking)
    }

    @Test
    fun `reasoning is kept, not discarded`() {
        val parts = ReasoningSplit.of("<think>The user wants colours.</think>Red.")
        assertEquals("The user wants colours.", parts.reasoning)
        assertEquals("Red.", parts.answer)
    }

    @Test
    fun `unclosed block mid-stream shows no answer and no raw tag`() {
        val parts = ReasoningSplit.of("<think>Let me cons")
        assertTrue(parts.thinking)
        assertEquals("", parts.answer)
        assertEquals("Let me cons", parts.reasoning)
    }

    @Test
    fun `leading whitespace before the tag still counts`() {
        val parts = ReasoningSplit.of("\n  <think>hm</think>Done.")
        assertEquals("hm", parts.reasoning)
        assertEquals("Done.", parts.answer)
    }

    @Test
    fun `a tag mentioned mid-answer is left alone`() {
        // The model is talking about reasoning tags, not emitting one.
        val raw = "Qwen writes <think> at the start of each reply."
        val parts = ReasoningSplit.of(raw)
        assertEquals("", parts.reasoning)
        assertEquals(raw, parts.answer)
        assertFalse(parts.thinking)
    }

    @Test
    fun `empty input is handled`() {
        val parts = ReasoningSplit.of("")
        assertEquals("", parts.answer)
        assertFalse(parts.thinking)
    }

    @Test
    fun `whitespace-only input is handled`() {
        val parts = ReasoningSplit.of("   \n ")
        assertFalse(parts.thinking)
        assertEquals("   \n ", parts.answer)
    }
}
