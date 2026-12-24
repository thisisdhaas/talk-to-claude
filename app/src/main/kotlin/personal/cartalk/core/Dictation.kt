package personal.cartalk.core

import java.util.Locale

/** One message dictated in pieces. It ends when the driver says "done" or goes quiet. */
object Dictation {
    sealed interface Result {
        data class Message(val text: String) : Result

        /** The driver said "cancel" or "scratch that". */
        data object Cancelled : Result

        /** Nothing was said at all. */
        data object Silence : Result
        data class Failed(val why: String) : Result
    }

    /** Spoken at the end of a message to send it straight away. */
    private val SEND = listOf("send it", "send", "done", "i'm done", "that's it", "over")
    private val CANCEL = listOf("scratch that", "cancel", "never mind", "nevermind", "cancel that")

    enum class Ending { NONE, SEND, CANCEL }

    /** Splits a trailing "done" or "cancel" off what was heard. */
    fun split(heard: String): Pair<String, Ending> {
        val text = heard.trim()
        val plain = text.lowercase(Locale.ROOT).trimEnd('.', '!', ',', '?', ' ')
        for ((words, ending) in listOf(CANCEL to Ending.CANCEL, SEND to Ending.SEND)) {
            val hit = words.firstOrNull { plain == it || plain.endsWith(" $it") } ?: continue
            val body = text.substring(0, minOf(text.length, plain.length - hit.length)).trimEnd(' ', ',', '.')
            return body to ending
        }
        return text to Ending.NONE
    }

    /**
     * Listens in stretches until the message is finished. The recognizer stops at each pause; listening again and
     * hearing nothing means the driver is done.
     */
    suspend fun take(ears: Ears, shown: (String) -> Unit): Result {
        val parts = mutableListOf<String>()
        fun so(far: String = "") = (parts + far).filter { it.isNotBlank() }.joinToString(" ")
        while (true) {
            when (val heard = ears.listen { shown(so(it)) }) {
                is Heard.Words -> {
                    val (body, ending) = split(heard.text)
                    if (ending == Ending.CANCEL) return Result.Cancelled
                    if (body.isNotBlank()) parts += body
                    shown(so())
                    if (ending == Ending.SEND) return if (parts.isEmpty()) Result.Silence else Result.Message(so())
                }
                Heard.Nothing -> return if (parts.isEmpty()) Result.Silence else Result.Message(so())
                is Heard.Failed -> return if (parts.isEmpty()) Result.Failed(heard.why) else Result.Message(so())
            }
        }
    }
}

/** Turns a reply on Claude's screen into something worth hearing. */
object Speech {
    private val fence = Regex("```.*?(```|$)", RegexOption.DOT_MATCHES_ALL)
    private val link = Regex("\\[([^\\]]+)]\\([^)]*\\)")
    private val marks = Regex("[*_#>`|]+")
    private val space = Regex("\\s+")

    fun clean(reply: String, max: Int = MAX): String {
        val text = reply.replace(fence, " (code on screen) ").replace(link, "$1").replace(marks, " ")
            .replace(space, " ").trim()
        if (text.length <= max) return text
        val cut = text.lastIndexOf(". ", max).takeIf { it > max / 2 }?.plus(1) ?: max
        return text.substring(0, cut).trim() + " ... The rest is on the screen."
    }

    /**
     * The reply that appeared after [sent]: everything below the last copy of the message on screen. If the message
     * has scrolled away, whatever text is new since [before].
     */
    fun reply(before: List<String>, after: List<String>, sent: String): String {
        val key = sent.trim().take(40)
        val at = after.indexOfLast { key.isNotEmpty() && it.startsWith(key) }
        val fresh = if (at >= 0) after.drop(at + 1) else after.filter { it !in before.toSet() }
        return fresh.filter { it.length > 1 && it != sent }.joinToString("\n")
    }

    const val MAX = 1500
}
