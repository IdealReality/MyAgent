package me.rerere.tts.controller

/**
 * Turns a *growing* assistant message into speakable sentences.
 *
 * The chat UI hands this class the entire text streamed so far, once per update. It keeps its own
 * cursor, so every character is looked at exactly once, and it only emits a segment when the text
 * has reached a natural end (sentence punctuation / line break). That lets TTS start on the first
 * sentence while the model is still writing, instead of waiting for the whole reply.
 *
 * No Android imports on purpose: the segmentation rules stay unit-testable on the JVM.
 */
class StreamingSpeechSegmenter(
    /** Only speak text inside quotes (“”, ‘’、「」、『』、" ") — the "read quoted only" setting. */
    private val readQuotedOnly: Boolean = false,
    /** Skip text inside brackets (() （）) — the "skip bracketed content" setting. */
    private val skipBrackets: Boolean = false,
    /** Force a segment break once this many speakable characters piled up without punctuation. */
    private val maxSegmentLength: Int = 60,
) {
    /** The text seen by the previous [feed] call; only a short tail is kept for the prefix check. */
    private var scannedText = ""
    private var scanned = 0

    /** Speakable characters collected since the last emitted segment. */
    private val pending = StringBuilder()

    /** Index inside [pending] right after the last soft punctuation, -1 when there is none. */
    private var softBoundary = -1

    private var inFence = false
    private var backticks = 0
    private var bracketDepth = 0

    /** Closing character of the quote we are inside, or `\u0000` when outside any quote. */
    private var quoteClose: Char = '\u0000'

    fun reset() {
        scannedText = ""
        scanned = 0
        pending.setLength(0)
        softBoundary = -1
        inFence = false
        backticks = 0
        bracketDepth = 0
        quoteClose = '\u0000'
    }

    /**
     * Consumes the text streamed so far and returns the segments that became speakable.
     *
     * [endOfStream] marks the message as finished: whatever is still pending is emitted as one
     * final segment. Calling it again with finished content is a no-op.
     */
    fun feed(text: String, endOfStream: Boolean = false): List<String> {
        if (!continuesScannedText(text)) reset()

        val out = ArrayList<String>(2)
        var i = scanned
        while (i < text.length) {
            val c = text[i]

            // ``` fenced blocks are never spoken: code, JSON and tool payloads read terribly.
            if (c == '`') {
                backticks++
                i++
                if (backticks == 3) {
                    inFence = !inFence
                    backticks = 0
                }
                continue
            }
            // One or two backticks are an inline-code marker: drop the marker, keep the words.
            if (backticks > 0) backticks = 0
            if (inFence) {
                i++
                continue
            }

            if (c == '(' || c == '（') {
                bracketDepth++
                i++
                continue
            }
            if (c == ')' || c == '）') {
                if (bracketDepth > 0) bracketDepth--
                i++
                continue
            }

            if (quoteClose != '\u0000') {
                if (c == quoteClose) {
                    quoteClose = '\u0000'
                    i++
                    continue
                }
            } else {
                val close = closingQuoteFor(c)
                if (close != '\u0000') {
                    quoteClose = close
                    i++
                    continue
                }
            }

            val speakable = (!skipBrackets || bracketDepth == 0) &&
                (!readQuotedOnly || quoteClose != '\u0000')
            if (!speakable) {
                i++
                continue
            }

            pending.append(c)
            if (isSoftBoundary(c)) softBoundary = pending.length
            if (isHardBoundary(c, text, i)) {
                emitPending(out)
            } else if (pending.length >= maxSegmentLength) {
                emitAtSoftBoundary(out)
            }
            i++
        }

        scanned = text.length
        scannedText = text
        if (endOfStream) emitPending(out)
        return out
    }

    /**
     * Cheap guard against the text being rewritten (regenerate, edit, interleaved tool round):
     * only the tail of what we already scanned is compared, so this stays O(1) per update instead
     * of re-hashing the whole message on every token.
     */
    private fun continuesScannedText(text: String): Boolean {
        if (scanned == 0) return true
        if (text.length < scanned) return false
        val lookback = minOf(scanned, 32)
        val from = scanned - lookback
        return text.regionMatches(from, scannedText, from, lookback)
    }

    private fun emitAtSoftBoundary(out: MutableList<String>) {
        if (softBoundary > 0 && softBoundary < pending.length) {
            val head = pending.substring(0, softBoundary)
            val rest = pending.substring(softBoundary)
            pending.setLength(0)
            pending.append(rest)
            softBoundary = -1
            addIfSpeakable(out, head)
        } else {
            emitPending(out)
        }
    }

    private fun emitPending(out: MutableList<String>) {
        if (pending.isEmpty()) {
            softBoundary = -1
            return
        }
        val segment = pending.toString()
        pending.setLength(0)
        softBoundary = -1
        addIfSpeakable(out, segment)
    }

    private fun addIfSpeakable(out: MutableList<String>, raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        // A lone "。" / "..." / emoji run has nothing to pronounce; do not spend a TTS call on it.
        if (trimmed.none { it.isLetterOrDigit() }) return
        out.add(trimmed)
    }

    private fun isSoftBoundary(c: Char): Boolean =
        c == '，' || c == ',' || c == '、' || c == '：'

    private fun isHardBoundary(c: Char, text: String, index: Int): Boolean = when (c) {
        '。', '！', '？', '!', '?', '…', '；', ';', '\n' -> true
        // A bare '.' only ends a sentence before whitespace: not "3.14", not "v1.2".
        // A period at the very end of the streamed text is held back, because the next token may
        // still turn "3." into "3.14"; endOfStream (or the whitespace that follows) flushes it.
        '.' -> index + 1 < text.length && text[index + 1].isWhitespace()
        else -> false
    }

    private fun closingQuoteFor(c: Char): Char = when (c) {
        '"' -> '"'
        '\u201C' -> '\u201D'
        '\u2018' -> '\u2019'
        '「' -> '」'
        '『' -> '』'
        else -> '\u0000'
    }
}
