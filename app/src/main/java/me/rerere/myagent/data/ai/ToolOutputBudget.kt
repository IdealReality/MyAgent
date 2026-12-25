package me.rerere.myagent.data.ai

/**
 * Character budget that spends [tokens] tokens under the same accounting as
 * `ContextCompactionPlanner.estimateTokens` — ASCII is 3 characters per token, everything else
 * is 1.
 *
 * [fromEnd] selects which slice of [text] the ratio is sampled from, and it must match the end
 * the preview actually keeps: a preview takes the first chars for its head and the last chars
 * for its tail. Sampling the head for both made a Chinese log header with an ASCII stack tail
 * get a tail budget of 1 char/token (a third of the room, silently dropping recent output), and
 * an ASCII header with a Chinese tail the mirror image (3x oversized).
 */
internal fun charsForTokenBudget(text: String, tokens: Int, fromEnd: Boolean = false): Int {
    if (tokens <= 0) return 0
    val sampleLength = minOf(text.length, 4_000)
    if (sampleLength == 0) return tokens * 3
    val offset = if (fromEnd) text.length - sampleLength else 0
    var nonAscii = 0
    for (index in offset until offset + sampleLength) {
        if (text[index].code > 0x7F) nonAscii++
    }
    val ascii = sampleLength - nonAscii
    val tokensPerSample = nonAscii + ascii / 3.0
    if (tokensPerSample <= 0.0) return tokens * 3
    val charsPerToken = sampleLength / tokensPerSample
    // Every token covers at least one character (the non-ASCII rule), so never go below it.
    return (tokens * charsPerToken).toInt().coerceAtLeast(tokens)
}
