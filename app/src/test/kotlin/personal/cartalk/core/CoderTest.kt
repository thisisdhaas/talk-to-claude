@file:OptIn(ExperimentalCoroutinesApi::class)

package personal.cartalk.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import personal.cartalk.core.Coder.Phase

/** Claude Code's list of sessions and one open session, as far as this app can tell them apart. */
private class CodePhone(private val scope: CoroutineScope) : Phone, Car, Ears, Mouth, Options {
    override var claudeInstalled = true
    override val claudeIsAssistant = false
    override var helperOn = true
    override var locked = false
    override val screenOn = true
    override var autoResume = true
    override var readAloud = true
    var inCar = true
    override var ready = true

    /** What the driver says, one stretch at a time. */
    val speech = ArrayDeque<Heard>()
    val said = mutableListOf<String>()
    val sent = mutableListOf<String>()
    var replyTakes = 5000L
    var opened = 0
    var keptAwake = false
    var released = 0

    private var screen = "closed"
    private var open: String? = null
    private var draft = ""
    private val chat = mutableListOf<String>()
    private var working = false
    lateinit var coder: Coder

    private enum class Control { ROW, SEND, MENU }

    override fun open(how: Opening): Boolean {
        assertEquals(Opening.CODE, how)
        opened++
        scope.launch {
            delay(300)
            coder.handedOff(true, "opened")
            delay(500)
            screen = "list"
        }
        return true
    }

    override fun claudeScreen(): ClaudeScreen {
        if (screen == "closed") return ClaudeScreen()
        val root = UiNode(right = 1080, bottom = 2400)
        root.add(UiNode(label = "Open menu", clickable = true, right = 120, bottom = 120, source = Control.MENU))
        if (screen == "list") {
            listOf("Fix flaky test", "Add dark mode").forEachIndexed { i, title ->
                val top = 300 + i * 130
                root.add(
                    UiNode(clickable = true, top = top, right = 1080, bottom = top + 120, source = Control.ROW)
                        .add(UiNode(title, left = 40, top = top, right = 900, bottom = top + 60)),
                )
            }
        } else {
            chat.forEachIndexed { i, text -> root.add(UiNode(text, top = 200 + i * 100, right = 1000, bottom = 290 + i * 100)) }
            if (working) root.add(UiNode(label = "Stop response", clickable = true, left = 900, top = 2100, right = 1040, bottom = 2240))
        }
        // Sending from the list's message box starts a new session.
        if (draft.isNotEmpty() && !working) {
            root.add(UiNode(label = "Send", clickable = true, left = 900, top = 2100, right = 1040, bottom = 2240, source = Control.SEND))
        }
        root.add(UiNode(draft.ifEmpty { "Reply to Claude" }, editable = true, left = 40, top = 2100, right = 880, bottom = 2240))
        return ClaudeScreen(listOf(root))
    }

    override fun press(node: UiNode): Boolean {
        when (node.source) {
            Control.ROW -> scope.launch {
                delay(400)
                open = node.children.first().text
                screen = "session"
            }
            Control.SEND -> {
                val message = draft
                draft = ""
                screen = "session"
                sent += message
                chat += message
                working = true
                scope.launch {
                    delay(replyTakes / 2)
                    chat += "Looking at it."
                    delay(replyTakes / 2)
                    chat += "Fixed: $message."
                    working = false
                }
            }
            else -> return false
        }
        return true
    }

    override fun type(node: UiNode, text: String): Boolean {
        assertTrue(node.editable)
        draft = text
        return true
    }

    override fun touch(node: UiNode) = false
    override fun goBack() {}
    override fun keepAwake(on: Boolean) {
        keptAwake = on
    }

    override fun connected() = inCar
    override fun connectedNow() = inCar

    override suspend fun listen(partial: (String) -> Unit): Heard {
        delay(2000)
        return speech.removeFirstOrNull() ?: Heard.Nothing.also { delay(3000) }
    }

    override fun release() {
        released++
    }

    var hushed = 0
    private var speaking: CompletableDeferred<Unit>? = null
    override suspend fun say(text: String) {
        said += text
        val done = CompletableDeferred<Unit>().also { speaking = it }
        scope.launch {
            delay(text.length * 50L)
            done.complete(Unit)
        }
        done.await()
    }

    override fun hush() {
        hushed++
        speaking?.complete(Unit)
    }

    val openSession get() = open
}

class CoderTest {
    private class Run(val test: TestScope) {
        val phone = CodePhone(test.backgroundScope)
        private val now = { test.currentTime }
        val lists = Lists(phone, Recents(), test.backgroundScope, now, idle = { true }, log = {})
        val coder = Coder(phone, phone, phone, phone, phone, lists, test.backgroundScope, now, log = {})
            .also { phone.coder = it }
        val phase get() = coder.state.value.phase

        fun pass(ms: Long) {
            test.advanceTimeBy(ms)
            test.runCurrent()
        }
    }

    private fun run(block: Run.() -> Unit) = runTest { Run(this).block() }

    @Test fun `a chosen session opens, the message is sent and the reply read aloud`() = run {
        phone.speech += Heard.Words("fix the parser done")
        coder.start("Add dark mode")
        pass(4000)
        assertEquals("Add dark mode", phone.openSession)
        pass(3000)
        assertEquals(listOf("fix the parser"), phone.sent)
        assertEquals(Phase.WORKING, phase)
        pass(9000)
        assertTrue(phone.said.any { "Fixed: fix the parser." in it })
        assertFalse(phone.said.any { it.startsWith("fix the parser") })
    }

    @Test fun `after the reply it listens again, and silence ends the session`() = run {
        phone.speech += Heard.Words("first")
        phone.speech += Heard.Nothing
        coder.start(null)
        pass(60_000)
        assertEquals(listOf("first"), phone.sent)
        assertEquals(Phase.IDLE, phase)
        assertFalse(phone.keptAwake)
        assertTrue(phone.released > 0)
    }

    @Test fun `the session list is remembered while passing through`() = run {
        coder.start("Fix flaky test")
        pass(4000)
        assertEquals(listOf("Fix flaky test", "Add dark mode"), lists.recents.of(Kind.CODE))
    }

    @Test fun `pause mid-reply stops everything`() = run {
        phone.speech += Heard.Words("go")
        phone.replyTakes = 60_000
        coder.start(null)
        pass(10_000)
        assertEquals(Phase.WORKING, phase)
        coder.stop()
        assertEquals(Phase.IDLE, phase)
        pass(120_000)
        assertTrue(phone.said.isEmpty())
    }

    @Test fun `no microphone permission is a problem before anything opens`() = run {
        phone.ready = false
        coder.start(null)
        assertEquals(Phase.PROBLEM, phase)
        assertEquals(0, phone.opened)
    }

    @Test fun `leaving the car ends it`() = run {
        phone.speech += Heard.Words("go")
        phone.replyTakes = 60_000
        coder.start(null)
        pass(10_000)
        phone.inCar = false
        pass(2000)
        assertEquals(Phase.IDLE, phase)
    }
}
