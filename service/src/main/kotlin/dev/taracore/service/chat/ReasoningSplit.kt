// Tara Core -- separating a reasoning model's private thinking from its answer.
// Copyright 2026 WeberQ Global Pvt. Ltd. Licensed under the Apache License 2.0.
package dev.taracore.service.chat

/**
 * An assistant reply split into the model's private reasoning and its answer.
 *
 * @property reasoning  what the model emitted inside `<think>...</think>`, trimmed.
 * @property answer     everything after the reasoning block.
 * @property thinking   true while a `<think>` has been seen but its closing tag
 *                      has not. During streaming this is the normal state for the
 *                      first second or two, and it is the reason this cannot be a
 *                      simple "delete every complete pair" replace: the closing tag
 *                      has not arrived yet, so there is no pair to match, and the
 *                      raw `<think>` would be shown to the user.
 */
data class ReplyParts(
    val reasoning: String,
    val answer: String,
    val thinking: Boolean,
)

/**
 * Splits reasoning-model output into its parts.
 *
 * Qwen3.5 -- the recommended model -- opens every reply with a `<think>` block,
 * usually an empty one for simple prompts. Rendered verbatim that puts a literal
 * `<think></think>` at the top of the very first reply a new user ever sees.
 *
 * Only a block at the *start* of the reply counts. A model that mentions the
 * characters `<think>` while answering a question about reasoning tags is talking,
 * not thinking, and its answer is left exactly as it came.
 */
object ReasoningSplit {

    private const val OPEN = "<think>"
    private const val CLOSE = "</think>"

    fun of(raw: String): ReplyParts {
        val lead = raw.indexOfFirst { !it.isWhitespace() }
        if (lead < 0 || !raw.startsWith(OPEN, startIndex = lead)) {
            return ReplyParts(reasoning = "", answer = raw, thinking = false)
        }
        val bodyStart = lead + OPEN.length
        val close = raw.indexOf(CLOSE, startIndex = bodyStart)
        if (close < 0) {
            // Still inside the block: everything so far is reasoning, and there is
            // no answer to show yet.
            return ReplyParts(
                reasoning = raw.substring(bodyStart).trim(),
                answer = "",
                thinking = true,
            )
        }
        return ReplyParts(
            reasoning = raw.substring(bodyStart, close).trim(),
            answer = raw.substring(close + CLOSE.length).trim(),
            thinking = false,
        )
    }
}
