@file:OptIn(ExperimentalCoroutinesApi::class)

package personal.cartalk.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test
import personal.cartalk.core.Dictation.Ending
import personal.cartalk.core.Dictation.Result

class DictationTest {
    private class ScriptedEars(vararg heard: Heard) : Ears {
        private val left = heard.toMutableList()
        override val ready = true
        override suspend fun listen(partial: (String) -> Unit) = left.removeFirstOrNull() ?: Heard.Nothing
        override fun release() {}
    }

    @Test fun `a trailing done sends`() {
        assertEquals("Fix the login bug" to Ending.SEND, Dictation.split("Fix the login bug done"))
        assertEquals("Fix the login bug" to Ending.SEND, Dictation.split("Fix the login bug. Done."))
        assertEquals("Run the tests" to Ending.SEND, Dictation.split("Run the tests, send it"))
    }

    @Test fun `done in the middle is part of the message`() {
        assertEquals("when it's done run the tests" to Ending.NONE, Dictation.split("when it's done run the tests"))
    }

    @Test fun `scratch that cancels`() {
        assertEquals(Ending.CANCEL, Dictation.split("rename everything scratch that").second)
    }

    @Test fun `pieces join until a pause`() = runTest {
        val ears = ScriptedEars(Heard.Words("Add a test"), Heard.Words("for the parser"), Heard.Nothing)
        assertEquals(Result.Message("Add a test for the parser"), Dictation.take(ears) {})
    }

    @Test fun `done ends it without waiting for a pause`() = runTest {
        val ears = ScriptedEars(Heard.Words("Add a test done"), Heard.Words("never heard"))
        assertEquals(Result.Message("Add a test"), Dictation.take(ears) {})
    }

    @Test fun `nothing said is silence`() = runTest {
        assertEquals(Result.Silence, Dictation.take(ScriptedEars(Heard.Nothing)) {})
    }

    @Test fun `the car screen sees the words so far`() = runTest {
        val shown = mutableListOf<String>()
        Dictation.take(ScriptedEars(Heard.Words("one"), Heard.Words("two"), Heard.Nothing)) { shown += it }
        assertEquals("one two", shown.last())
    }
}

class SpeechTest {
    @Test fun `code blocks and markdown aren't read out`() {
        val reply = "**Done.** I changed `main.kt`:\n```kotlin\nfun x() = 1\n```\nSee [the PR](https://x)."
        assertEquals("Done. I changed main.kt : (code on screen) See the PR.", Speech.clean(reply))
    }

    @Test fun `long replies are cut at a sentence`() {
        val reply = "One sentence here. ".repeat(200)
        val spoken = Speech.clean(reply, max = 100)
        assert(spoken.endsWith("The rest is on the screen.")) { spoken }
        assert(spoken.length < 150) { spoken }
    }

    @Test fun `the reply is what follows the sent message`() {
        val before = listOf("Old question", "Old answer", "Placeholder")
        val after = listOf("Old question", "Old answer", "Fix the bug", "Fixed it in parser.kt.", "All tests pass.")
        assertEquals("Fixed it in parser.kt.\nAll tests pass.", Speech.reply(before, after, "Fix the bug"))
    }

    @Test fun `without the message on screen, new text is the reply`() {
        val before = listOf("a", "bb")
        assertEquals("cc", Speech.reply(before, listOf("bb", "cc"), "gone"))
    }
}
