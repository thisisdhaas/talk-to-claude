package personal.cartalk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs a spoken conversation with a Claude Code session, which has no voice mode: opens the session, listens to the
 * driver, types the message into Claude's message box, sends it, waits for the reply and reads it aloud. Then it
 * listens again, until the driver presses pause or says nothing.
 *
 * A stopgap. Once Claude has a live voice mode for code sessions, [Talk] can drive that and this goes away.
 *
 * Call it from one thread only, the one [scope] runs on.
 */
class Coder(
    private val phone: Phone,
    private val car: Car,
    private val ears: Ears,
    private val mouth: Mouth,
    private val options: Options,
    private val lists: Lists,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    enum class Phase { IDLE, STARTING, LISTENING, SENDING, WORKING, READING, PROBLEM }

    data class State(val phase: Phase, val detail: String = "") {
        val busy get() = phase != Phase.IDLE && phase != Phase.PROBLEM
    }

    private val _state = MutableStateFlow(State(Phase.IDLE))
    val state: StateFlow<State> = _state.asStateFlow()
    val busy get() = state.value.busy
    private val phase get() = state.value.phase

    private var job: Job? = null
    private var openedAt: Long? = null
    private var inCar = false

    /** Opens the code session called [title], or a new one, and starts listening. */
    fun start(title: String?) {
        if (busy) return
        log("Code: start, " + if (title == null) "new session" else "chosen session")
        val trouble = when {
            !phone.claudeInstalled -> "The Claude app isn't installed"
            !phone.helperOn -> "When parked, turn on the helper in Talk to Claude"
            !ears.ready -> "When parked, allow the microphone in Talk to Claude"
            phone.locked -> "When parked, unlock your phone, then try again"
            else -> null
        }
        if (trouble != null) return problem(trouble)
        if (title != null) lists.recents.used(Kind.CODE, title)
        openedAt = null
        inCar = car.connectedNow()
        set(Phase.STARTING, "Opening Claude Code")
        phone.keepAwake(true)
        lists.codeScreenComing()
        if (!phone.open(Opening.CODE)) return problem("Android wouldn't open Claude")
        replace { run(title) }
    }

    /** Ends the session. Whatever Claude is doing carries on in the app. */
    fun stop() {
        if (!busy) return
        log("Code: stop")
        finish("")
    }

    /** Play pressed mid-session: skip the rest of a reply and listen. */
    fun skip() {
        if (phase == Phase.READING) mouth.hush()
    }

    /** Whether [Phone.open] got as far as opening Claude. */
    fun handedOff(ok: Boolean, why: String) {
        if (phase != Phase.STARTING) return
        if (ok) openedAt = now() else problem(why)
    }

    fun helperChanged() {
        if (!phone.helperOn && busy) problem("The helper was turned off")
    }

    // ---- the session ----

    private suspend fun run(title: String?) {
        if (!openSession(title)) return
        while (true) {
            if (leftCar()) return
            set(Phase.LISTENING, LISTEN_HINT)
            val message = when (val result = Dictation.take(ears) { set(Phase.LISTENING, it.ifEmpty { LISTEN_HINT }) }) {
                is Dictation.Result.Message -> result.text
                Dictation.Result.Cancelled -> {
                    log("Code: message cancelled")
                    say("Cancelled.")
                    continue
                }
                Dictation.Result.Silence -> return finish("Nothing heard, stopped listening")
                is Dictation.Result.Failed -> return problem("Couldn't hear you: ${result.why}")
            }
            if (leftCar()) return
            set(Phase.SENDING, message)
            val before = phone.claudeScreen().texts
            if (!send(message)) return
            set(Phase.WORKING, "Claude is working")
            val reply = awaitReply(before, message) ?: return
            if (options.readAloud && reply.isNotBlank()) {
                set(Phase.READING, "Press play to skip")
                say(Speech.clean(reply))
            } else {
                say("Claude replied.")
            }
        }
    }

    /** Waits for Claude Code's screen and, for a chosen session, opens it. False if that failed. */
    private suspend fun openSession(title: String?): Boolean {
        val started = now()
        val finder = title?.let { Finder(phone, now, log, it) }
        var openedRowAt: Long? = null
        while (true) {
            delay(TICK)
            if (leftCar()) return false
            if (now() - started > GIVE_UP_AFTER) {
                log("Code: gave up opening. Buttons:\n" + phone.claudeScreen().describeButtons())
                problem(if (title == null) "Claude Code didn't open" else "Couldn't find that code session")
                return false
            }
            val opened = openedAt ?: continue
            if (now() - opened < LET_SCREEN_LOAD) continue
            val screen = phone.claudeScreen()
            if (screen.isEmpty) continue
            lists.look(screen)
            if (finder != null && openedRowAt == null) {
                if (finder.step(screen)) openedRowAt = now()
                continue
            }
            if (openedRowAt?.let { now() - it < LET_SCREEN_LOAD } == true) continue
            if (screen.composer != null) {
                log("Code: session open")
                return true
            }
        }
    }

    /** Types the message and presses send. */
    private suspend fun send(message: String): Boolean {
        val box = phone.claudeScreen().composer ?: return problem("Couldn't find Claude's message box").let { false }
        if (!phone.type(box, message)) return problem("Couldn't type into Claude").let { false }
        repeat(8) {
            delay(TICK)
            val button = phone.claudeScreen().sendButton
            if (button != null && phone.press(button)) {
                log("Code: sent a message of ${message.length} characters")
                return true
            }
        }
        log("Code: no send button. Buttons:\n" + phone.claudeScreen().describeButtons())
        problem("Couldn't find Claude's send button")
        return false
    }

    /** Waits until Claude stops working and its text settles, then returns the reply. Null if the session ended. */
    private suspend fun awaitReply(before: List<String>, message: String): String? {
        val sentAt = now()
        var last = before
        var changedAt = now()
        while (true) {
            delay(REPLY_TICK)
            if (leftCar()) return null
            val screen = phone.claudeScreen()
            if (screen.isEmpty) continue
            val texts = screen.texts
            if (texts != last) {
                last = texts
                changedAt = now()
            }
            val reply = Speech.reply(before, texts, message)
            val settled = now() - changedAt >= if (screen.working) STUCK_FOR else SETTLE_FOR
            if (now() - sentAt > MIN_WAIT && reply.isNotBlank() && settled) return reply
            if (now() - sentAt > MAX_WAIT) {
                log("Code: gave up waiting for the reply")
                return reply
            }
        }
    }

    private suspend fun say(text: String) {
        mouth.say(text)
    }

    private fun leftCar(): Boolean {
        val connected = car.connected()
        if (connected) inCar = true
        if (!inCar || connected) return false
        log("Code: the car disconnected")
        finish("")
        return true
    }

    // ---- the end of it ----

    private fun finish(detail: String) {
        cleanUp()
        set(Phase.IDLE, detail)
    }

    private fun problem(what: String) {
        log("Code problem: $what")
        cleanUp()
        set(Phase.PROBLEM, what)
    }

    private fun cleanUp() {
        val running = job
        job = null
        mouth.hush()
        ears.release()
        phone.keepAwake(false)
        running?.cancel()
    }

    private fun replace(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch { block() }
    }

    private fun set(phase: Phase, detail: String = "") {
        _state.value = State(phase, detail)
    }

    private companion object {
        const val TICK = 350L
        const val REPLY_TICK = 700L
        const val GIVE_UP_AFTER = 20_000L
        const val LET_SCREEN_LOAD = 1800L

        /** No change on screen for this long and no stop button: the reply is finished. */
        const val SETTLE_FOR = 3000L

        /** The stop button can outlive the work. Read anyway after this long without change. */
        const val STUCK_FOR = 20_000L
        const val MIN_WAIT = 2000L
        const val MAX_WAIT = 15 * 60 * 1000L

        const val LISTEN_HINT = "Speak, then say \"done\" or pause"
    }
}
