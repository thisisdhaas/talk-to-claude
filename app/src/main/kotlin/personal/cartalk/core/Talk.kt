package personal.cartalk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Runs one conversation: opens Claude, starts voice mode, presses "Tap to resume", and stops.
 *
 * It never pauses or plays music. Android pauses the music when Claude takes the audio and hands the audio back when
 * Claude closes, and the music app then carries on by itself, but only if nobody else pressed pause.
 *
 * Call it from one thread only, the one [scope] runs on. [now] is in milliseconds and never goes back.
 */
class Talk(
    private val phone: Phone,
    private val audio: Audio,
    private val car: Car,
    private val options: Options,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    enum class Phase { IDLE, STARTING, TALKING, STOPPING, PROBLEM }

    data class State(val phase: Phase, val detail: String = "", val fresh: Boolean = true) {
        val busy get() = phase == Phase.STARTING || phase == Phase.TALKING
    }

    private val _state = MutableStateFlow(State(Phase.IDLE))
    val state: StateFlow<State> = _state.asStateFlow()
    val busy get() = state.value.busy
    private val phase get() = state.value.phase

    private val policy = ResumePolicy()
    private var touchedBanner = false
    private var chat: Chat? = null

    /** The running conversation, or the closing of it. A new one always replaces it. */
    private var job: Job? = null

    /** Looks after a Claude that was opened without this app. */
    private var watch: Job? = null

    /** The driver ended it. Don't bring Claude back until voice mode is opened again. */
    private var stopped = false
    private var microphoneClosedSinceStop = false
    private var noPlainPlayUntil = Long.MIN_VALUE

    /** The car may send "play" by itself just after audio changes hands. That must not bring Claude straight back. */
    val plainPlayAllowed get() = !busy && phase != Phase.STOPPING && now() >= noPlainPlayUntil

    init {
        audio.onMusicStarted = ::musicStarted
    }

    /** A click or assistant request can still open voice mode after our startup job is cancelled. */
    private enum class Voice {
        NONE, BUTTON, ASSISTANT, OPEN;

        val pending get() = this == BUTTON || this == ASSISTANT
    }

    /** What is known about one conversation. */
    private inner class Chat(val fresh: Boolean, title: String?) {
        val startedAt = now()

        /** Set for a chat the driver picked by name. Null once it has been opened. */
        var finder = title?.let { Finder(phone, now, log, it) }
        val picked = title != null
        var pickedAt: Long? = null

        /** When Claude was opened, or null while that is still going on. */
        var openedAt: Long? = null
        var voice = Voice.NONE
        var lastRetryAt: Long? = null
        var talkingSince = startedAt

        /** Claude has been heard, so from then on silence means it's gone. */
        var heard = false

        /** The car was connected at some point, so the conversation ends with the drive. */
        var inCar = car.connectedNow()
        private var callBefore = audio.callSound
        private var microphoneBefore = audio.microphoneOpen

        /** Audio is anonymous. Only adopt pre-existing audio when Keep talking finds Claude in voice mode. */
        fun alive(screen: ClaudeScreen): Boolean {
            val call = audio.callSound
            val microphone = audio.microphoneOpen
            val adopt = !fresh && !picked && voice == Voice.NONE && screen.voiceOpen && !audio.inPhoneCall
            callBefore = callBefore && call && !adopt
            microphoneBefore = microphoneBefore && microphone && !adopt
            return (call && !callBefore) || (microphone && !microphoneBefore)
        }

        fun disconnected(refresh: Boolean = false): Boolean {
            val connected = if (refresh) car.connectedNow() else car.connected()
            if (connected) inCar = true
            return inCar && !connected
        }

        fun target(screen: ClaudeScreen) = when {
            fresh -> screen.newChat
            finder != null -> null
            else -> screen
        }
    }

    // ---- what the car, the phone's screen and the helper ask for ----

    /** Starts a conversation in a new chat, the one that was open last, or the one called [title]. */
    fun start(fresh: Boolean, title: String? = null) {
        if (busy) return
        val fresh = fresh && title == null
        log("Start, " + if (fresh) "new chat" else if (title != null) "chosen chat" else "current chat")
        val trouble = when {
            !phone.claudeInstalled -> "The Claude app isn't installed"
            !phone.helperOn -> "When parked, turn on the helper in Talk to Claude"
            phone.locked -> "When parked, unlock your phone, then try again"
            else -> null
        }
        if (trouble != null) return problem(trouble)

        val chat = Chat(fresh, title).also { this.chat = it }
        stopped = false
        touchedBanner = false
        policy.reset(now())
        set(Phase.STARTING, "Opening Claude")
        phone.keepAwake(true)
        if (!phone.open(if (fresh) Opening.NEW_CHAT else Opening.CURRENT_CHAT)) return problem(CANT_OPEN)
        replaceJob { converse(chat) }
    }

    /** Ends the conversation. */
    fun stop() {
        if (!busy) return
        log("Stop")
        close("Stopping Claude")
    }

    /** Play was pressed on the tile during a conversation: get a paused Claude going again. */
    fun resumeNow() {
        if (phase != Phase.TALKING) return
        policy.reset(now())
        if (phone.claudeScreen().isEmpty) phone.open(Opening.CURRENT_CHAT)
    }

    /** Whether [Phone.open] got as far as opening Claude. */
    fun handedOff(ok: Boolean, why: String) {
        log("Hand-off: $why")
        if (phase != Phase.STARTING) return
        if (ok) chat?.openedAt = now() else problem(why)
    }

    /** Android can defer the assistant hand-off, or require several attempts. Check each one. */
    fun mayInvokeAssistant(): Boolean {
        val chat = chat ?: return false
        if (chat.voice != Voice.ASSISTANT) return false
        if (phase == Phase.STARTING && !chat.disconnected(refresh = true)) return true
        chat.voice = Voice.NONE
        if (phase == Phase.STARTING) carLeft()
        return false
    }

    fun helperChanged() {
        if (!phone.helperOn && busy) problem("The helper was turned off")
    }

    /** Claude's screen changed. Outside a conversation this matters only in the car. */
    fun claudeChanged() {
        if (busy || phase == Phase.STOPPING || watch?.isActive == true) return
        if (!options.autoResume || !car.connected()) return
        watch = scope.launch {
            delay(250)
            watchClaude()
        }
    }

    /** Music came on. During a conversation that means you're done with Claude, wherever Claude is on the phone. */
    private fun musicStarted() {
        if (phase != Phase.TALKING || audio.inPhoneCall) return
        if (now() - (chat?.talkingSince ?: return) <= 1500) return
        log("You started music, closing Claude's voice mode")
        close("Back to your music")
    }

    // ---- a conversation ----

    private suspend fun converse(chat: Chat) {
        if (!startVoice(chat)) return
        policy.reset(now())
        chat.talkingSince = now()
        set(Phase.TALKING)
        follow(chat)
    }

    /** Gets voice mode going. False if it didn't start. */
    private suspend fun startVoice(chat: Chat): Boolean {
        var attempts = 0
        var nextAttempt = chat.startedAt
        while (true) {
            delay(TICK)
            if (chat.disconnected()) {
                carLeft()
                return false
            }
            val screen = phone.claudeScreen()
            val alive = chat.alive(screen)
            val openFor = chat.openedAt?.let { now() - it }
            // For a new chat, voice mode left over from the previous one doesn't count.
            val ours = chat.voice.pending || (!chat.fresh && !chat.picked)
            if (openFor != null && ours && (alive || screen.voiceOpen)) {
                log("Voice mode is open, " + if (screen.banner != null) "paused" else "microphone ${microphone()}")
                chat.heard = alive
                chat.voice = Voice.OPEN
                return true
            }

            val age = now() - chat.startedAt
            if (age >= GIVE_UP_AFTER) {
                log("Gave up starting. Buttons:\n" + screen.describeButtons())
                if (chat.voice.pending) close("Stopping Claude", "Couldn't confirm voice mode")
                else problem("Claude opened, but voice mode didn't start")
                return false
            }
            if (openFor == null || openFor <= LET_CHAT_LOAD || chat.voice == Voice.ASSISTANT || screen.voiceOpen) continue
            chat.finder?.let { finder ->
                if (finder.step(screen)) {
                    chat.finder = null
                    chat.pickedAt = now()
                }
            }
            if (chat.pickedAt?.let { now() - it <= LET_CHAT_LOAD } == true) continue
            val target = chat.target(screen) ?: continue

            // Android can accept a click that Claude ignores. Retry only while the requested composer
            // still shows its voice button, before we've ever seen or heard voice mode.
            val button = if (attempts < 3 && now() >= nextAttempt) target.voiceButton else null
            val tryAssistant = !chat.picked && chat.voice == Voice.NONE && age >= TRY_ASSISTANT_AFTER && phone.claudeIsAssistant
            if (button == null && !tryAssistant) continue
            if (chat.disconnected(refresh = true)) {
                carLeft()
                return false
            }
            if (button != null) {
                attempts++
                nextAttempt = now() + RETRY_VOICE_AFTER
                if (phone.press(button)) {
                    if (chat.voice == Voice.BUTTON) chat.lastRetryAt = now()
                    chat.voice = Voice.BUTTON
                    log("Pressed Claude's voice button (attempt $attempts)")
                    continue
                }
            }
            if (tryAssistant) {
                log("Couldn't press the voice button, trying the assistant. Buttons:\n" + screen.describeButtons())
                chat.voice = Voice.ASSISTANT
                if (!phone.open(Opening.ASSISTANT)) {
                    problem(CANT_OPEN)
                    return false
                }
            }
        }
    }

    /** A hang-up always ends this session, even when it happens shortly after launch. */
    private suspend fun follow(chat: Chat) {
        var lastActive = now()
        var goneSince: Long? = null
        var onScreen = true
        var described = false
        while (true) {
            delay(TICK)
            val screen = phone.claudeScreen()
            handleBanner(screen.banner)
            if (phase != Phase.TALKING) return

            if (chat.disconnected()) {
                carLeft()
                return
            }
            if (onScreen == screen.isEmpty) {
                onScreen = !onScreen
                log(
                    if (onScreen) "Claude is on the phone's screen"
                    else "Claude left the phone's screen (screen ${if (phone.screenOn) "on" else "off"})",
                )
            }

            val alive = chat.alive(screen)
            chat.heard = chat.heard || alive
            val open = alive || screen.voiceOpen
            if (open) lastActive = now()
            // Never heard it at all: fall back to what the screen says.
            val gone = !open && (chat.heard || screen.voiceButton != null)
            val since = if (gone) goneSince ?: now() else null
            goneSince = since
            val goneFor = since?.let { now() - it } ?: 0
            if (goneFor > 2500 || now() - lastActive > QUIET_END) {
                ended()
                return
            }
            if (!described && screen.banner == null && !screen.isEmpty && now() - chat.startedAt > 6000) {
                described = true
                log("Voice mode buttons:\n" + screen.describeButtons())
            }
            if (now() - chat.startedAt > MAX_LENGTH) {
                stop()
                return
            }
        }
    }

    private fun handleBanner(banner: UiNode?) {
        if (banner == null) touchedBanner = false
        if (!options.autoResume) return
        val action = policy.next(
            now(), banner != null, audio.musicPlaying, audio.musicJustStarted, audio.promptPlaying, audio.inPhoneCall,
        )
        when (action) {
            ResumePolicy.Action.TAP -> if (banner != null) resume(banner)
            ResumePolicy.Action.LET_MUSIC_WIN -> if (phase == Phase.TALKING) close("Back to your music")
            ResumePolicy.Action.GIVE_UP -> {
                log("Claude keeps getting paused, giving up")
                if (phase == Phase.TALKING) close("Stopping Claude", "Something else keeps taking the audio")
            }
            ResumePolicy.Action.NONE -> {}
        }
    }

    private fun resume(banner: UiNode) {
        val talking = phase == Phase.TALKING
        // Without the car, only a conversation that never was in the car is resumed.
        if ((!talking || chat?.inCar == true) && !car.connectedNow()) {
            if (talking) carLeft()
            return
        }
        val button = ClaudeScreen.bannerButton(banner)
        // A gesture can land on a different control while Android is still showing us the old banner.
        // Wait until it has disappeared before allowing another coordinate tap.
        if (button == null && touchedBanner) return
        val ok = if (button != null) phone.press(button) else phone.touch(banner).also { touchedBanner = it }
        log("Pressed \"Tap to resume\" (${if (button != null) "button" else "touch"}): $ok")
    }

    /**
     * Android Auto pauses Claude when the car goes off. Pressing "Tap to resume" then would leave the phone listening
     * after the driver has walked away.
     */
    private fun carLeft() {
        log("The car disconnected, closing Claude's voice mode")
        close("Stopping Claude")
    }

    // ---- the end of it ----

    private fun close(why: String, detail: String = "") {
        val chat = chat ?: return
        markStopped()
        set(Phase.STOPPING, why)
        replaceJob { closeVoice(chat, detail) }
    }

    /**
     * Leaves Claude's voice mode, which hands the audio back to the music. A voice mode that is only paused, or that
     * sits behind another app, keeps hold of the audio and cuts the music off again.
     */
    private suspend fun closeVoice(chat: Chat, detail: String) {
        val since = now()
        var askedAt = since
        var stopPresses = 0
        var quiet = 0
        var broughtForward = false
        var openedNewChat = false
        var acceptedStop = false
        while (true) {
            val screen = phone.claudeScreen()
            val alive = chat.alive(screen)
            if (alive || screen.voiceOpen) chat.voice = Voice.OPEN
            val hidden = screen.isEmpty && chat.voice == Voice.OPEN && !acceptedStop
            // After an accepted stop, controls can linger in Android's cache. A pause banner still needs closing.
            val staleControls = acceptedStop && chat.heard && screen.banner == null
            val silent = !chat.voice.pending && !alive && !hidden && (!screen.voiceOpen || staleControls)
            quiet = if (silent) quiet + 1 else 0
            // If Android delivered more than one click, the second launch may outlive the first.
            val retryPending = chat.lastRetryAt?.let { now() - it < CLOSE_TIMEOUT } ?: false
            if (quiet >= 2 && !retryPending) return closed(true, detail)

            if (!phone.helperOn || now() - since > CLOSE_TIMEOUT) {
                // A full startup timeout plus the late-launch wait, still on the idle composer.
                // Leave any existing music alone. A user cancellation can arrive much earlier.
                if (chat.voice == Voice.BUTTON && chat.target(screen)?.voiceButton != null) {
                    return closed(since - chat.startedAt >= GIVE_UP_AFTER, detail)
                }
                log("Couldn't close voice mode" + if (screen.isEmpty) "" else ". Buttons:\n" + screen.describeButtons())
                log("Taking the audio instead: " + audio.interrupt())
                return closed(false, detail)
            }
            var wait = 300L
            if (!silent && !chat.voice.pending) {
                when {
                    screen.voiceOpen && stopPresses < 4 -> {
                        if (pressStop(screen)) acceptedStop = true
                        stopPresses++
                        wait = 600
                    }
                    screen.isEmpty && !broughtForward -> {
                        log("Claude isn't on the phone's screen, bringing it up to close it")
                        broughtForward = true
                        askedAt = now()
                        phone.open(Opening.CURRENT_CHAT)
                    }
                    !screen.voiceOpen && !openedNewChat && now() - askedAt > 4000 -> {
                        log("Claude's controls don't show up, opening a new chat to end the old one")
                        openedNewChat = true
                        phone.open(Opening.NEW_CHAT)
                        wait = 1000
                    }
                }
            }
            delay(wait)
        }
    }

    private fun pressStop(screen: ClaudeScreen): Boolean {
        val button = screen.endButton
        if (button != null) {
            val ok = phone.press(button)
            log("Pressed Claude's stop button" + if (ok) "" else ", but it was already gone")
            return ok
        }
        log("No stop button recognised, going back. Buttons:\n" + screen.describeButtons())
        phone.goBack()
        return false
    }

    private fun closed(ok: Boolean, detail: String) {
        log(if (ok) "Voice mode is closed" else "Voice mode may still be open")
        // The watcher ignores screen events during STOPPING. This may be its only chance to observe silence.
        microphoneClosedSinceStop = ok && !audio.microphoneOpen
        noPlainPlayUntil = now() + 2500
        phone.keepAwake(false)
        set(Phase.IDLE, if (ok) detail else "Claude may still be listening")
    }

    /** It ended without us closing it. */
    private fun ended() {
        log("Conversation over")
        markStopped()
        microphoneClosedSinceStop = !audio.microphoneOpen
        phone.keepAwake(false)
        set(Phase.IDLE)
    }

    private fun problem(what: String) {
        log("Problem: $what")
        job?.cancel()
        phone.keepAwake(false)
        set(Phase.PROBLEM, what)
    }

    private fun markStopped() {
        stopped = true
        microphoneClosedSinceStop = false
    }

    // ---- Claude opened without this app ----

    /**
     * Claude can also be opened with the power button. In the car its banner is handled the same way, unless the
     * driver just ended the conversation.
     */
    private suspend fun watchClaude() {
        while (!busy && phase != Phase.STOPPING && phone.helperOn && options.autoResume && car.connected()) {
            val screen = phone.claudeScreen()
            if (driverIsDone(screen)) return
            val banner = screen.banner
            if (banner == null && !audio.microphoneOpen) policy.reset(now())
            handleBanner(banner)
            if (banner == null || policy.done) return
            delay(TICK)
        }
    }

    /** True from the moment the driver ends a conversation until voice mode is opened again. */
    private fun driverIsDone(screen: ClaudeScreen): Boolean {
        if (!stopped) return false
        if (!audio.microphoneOpen) microphoneClosedSinceStop = true
        else if (microphoneClosedSinceStop && screen.voiceOpen && screen.banner == null) {
            stopped = false
            policy.reset(now())
        }
        return stopped
    }

    // ---- helpers ----

    private fun replaceJob(block: suspend () -> Unit) {
        job?.cancel()
        job = scope.launch { block() }
    }

    private fun set(phase: Phase, detail: String = "") {
        _state.value = State(phase, detail, fresh = chat?.fresh ?: true)
        audio.claudeIsOn(phase == Phase.TALKING)
    }

    private fun microphone() = if (audio.microphoneOpen) "open" else "closed"

    private companion object {
        const val TICK = 350L

        /** After this long without a voice button, try the assistant route once. */
        const val TRY_ASSISTANT_AFTER = 8000L
        const val RETRY_VOICE_AFTER = 3500L
        const val GIVE_UP_AFTER = 16000L
        const val CLOSE_TIMEOUT = 11000L

        /** Claude may still show the previous chat for a moment. Don't press the voice button in that one. */
        const val LET_CHAT_LOAD = 1800L

        /** Nothing listening, playing or paused for this long: the conversation is over. */
        const val QUIET_END = 25000L
        const val MAX_LENGTH = 2 * 60 * 60 * 1000L

        const val CANT_OPEN = "Android wouldn't open Claude"
    }
}
