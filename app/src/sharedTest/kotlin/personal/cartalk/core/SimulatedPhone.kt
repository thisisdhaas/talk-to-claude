package personal.cartalk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A phone in a car, with the Claude app, a music app, spoken directions, calls and Android Auto. It behaves the way a
 * Pixel 11 was seen to behave, and no better than that: check on a real phone before trusting it.
 */
class SimulatedPhone(private val scope: CoroutineScope, private val now: () -> Long) : Phone, Audio, Car, Options {
    enum class Screen { CLOSED, CHAT, NEW_CHAT, VOICE, PAUSED }

    /** Told about Claude's screen and about opening it, like the real one. */
    lateinit var talk: Talk

    // ---- the situation, for a test to set ----

    override var claudeInstalled = true
    override var claudeIsAssistant = false
    override var helperOn = true
    override var locked = false
    override var screenOn = true
    override var autoResume = true
    override var readAloud = true
    override var inPhoneCall = false
    var inCar = true
    var handsFree = true

    /** How long Claude takes to open a new chat. */
    var loadTime = 1500L
    var voiceStartTime = 600L
    var voiceButtonHasName = true
    var rejectVoicePress = false
    var ignoredVoicePresses = 0
    var endButtonHasName = true
    var bannerIsButton = true
    var rejectResume = false
    var closesOnBack = true

    /** Android Auto takes the audio the first time voice mode opens. */
    var androidAutoGrabsFirst = true
    var alwaysGrabbed = false

    /** Claude takes the audio back from music that was started while it talks. */
    var claudeTakesBack = false

    /** The car jumps back to our tile for as long as it says it's playing. */
    var carTakesBack = false
    var musicDiesAfter = 700L

    /** Claude is behind another app. */
    var hidden = false

    /** The app sees the screen as it was this long ago. */
    var staleFor = 0L

    // ---- what happened ----

    var screen = Screen.CLOSED
        private set

    /** Claude's voice mode is running, whatever its screen shows. */
    var alive = false
        private set
    var music = false
    var keptAwake = false
        private set
    var taps = 0
        private set
    var touches = 0
        private set
    var screenReads = 0
        private set
    var voicePresses = 0
        private set
    var backs = 0
        private set
    var openedNew = 0
        private set
    var openedAssistant = 0
        private set
    var cutOffs = 0
        private set
    var interruptions = 0
        private set

    /** Pressed something that wasn't there any more. */
    var deadPresses = 0
        private set

    private var musicWaits = false
    private var grabbedOnce = false
    private val shown = mutableListOf<Pair<Long, Screen>>()

    private fun later(ms: Long, what: () -> Unit) {
        scope.launch {
            delay(ms)
            what()
        }
    }

    // ---- the Claude app ----

    fun show(next: Screen) {
        if (shown.isEmpty()) shown += 0L to screen
        shown += now() to next
        screen = next
        later(0) { talk.claudeChanged() }
    }

    private val seenScreen get() = shown.lastOrNull { it.first <= now() - staleFor }?.second ?: screen

    override fun open(how: Opening): Boolean {
        later(300) {
            hidden = false
            when {
                how == Opening.ASSISTANT -> {
                    if (!talk.mayInvokeAssistant()) return@later
                    openedAssistant++
                    later(800) { openVoice() }
                }
                how == Opening.CURRENT_CHAT && screen != Screen.CLOSED -> later(400) { show(screen) }
                else -> {
                    openedNew++
                    later(loadTime) { hangUp(Screen.NEW_CHAT) }
                }
            }
            talk.handedOff(true, "opened $how")
        }
        return true
    }

    fun openVoice() {
        alive = true
        takeAudio()
        val grabbed = promptPlaying || alwaysGrabbed || (androidAutoGrabsFirst && !grabbedOnce)
        if (grabbed) grabbedOnce = true
        show(if (grabbed) Screen.PAUSED else Screen.VOICE)
    }

    /** Closes voice mode and leaves the chat open. */
    fun hangUp(next: Screen = Screen.CHAT) {
        alive = false
        later(100) {
            if (!alive && musicWaits) {
                musicWaits = false
                music = true
            }
        }
        show(next)
    }

    private fun resumeVoice() {
        taps++
        later(200) {
            if (screen != Screen.PAUSED) return@later
            takeAudio()
            show(Screen.VOICE)
            if (alwaysGrabbed || promptPlaying) later(400) { if (screen == Screen.VOICE) show(Screen.PAUSED) }
        }
    }

    override fun press(node: UiNode): Boolean {
        if (seenScreen != screen) {
            deadPresses++
            return false
        }
        when (node.source) {
            Control.BANNER -> if (rejectResume) return false else resumeVoice()
            Control.END -> hangUp()
            Control.VOICE -> {
                voicePresses++
                if (rejectVoicePress) return false
                if (voicePresses <= ignoredVoicePresses) return true
                later(voiceStartTime) { openVoice() }
            }
            else -> throw AssertionError("pressed the wrong thing: '${node.text}' '${node.label}'")
        }
        return true
    }

    override fun touch(node: UiNode): Boolean {
        touches++
        if (seenScreen != screen) throw AssertionError("touched a spot where something else is now")
        if (!node.text.startsWith("Paused while")) throw AssertionError("touched the wrong thing: ${node.text}")
        resumeVoice()
        return true
    }

    override fun type(node: UiNode, text: String) = throw AssertionError("typed into a voice chat")

    override fun goBack() {
        backs++
        if (closesOnBack) hangUp()
    }

    override fun keepAwake(on: Boolean) {
        keptAwake = on
    }

    private enum class Control { BANNER, END, VOICE }

    override fun claudeScreen(): ClaudeScreen {
        screenReads++
        val screen = seenScreen
        if (screen == Screen.CLOSED || hidden) return ClaudeScreen()
        val root = UiNode(right = 1080, bottom = 2424)
        val quote = "Earlier you said Claude showed \"$BANNER\" and then asked for an unlock, with or without music"
        root.add(UiNode(quote, clickable = true, left = 54, top = 500, right = 1026, bottom = 700))
        root.add(UiNode("Claude keeps listening until you stop", left = 54, top = 720, right = 1026, bottom = 800))
        if (screen == Screen.NEW_CHAT) {
            root.add(UiNode(label = "Ask Claude"))
            root.add(UiNode(label = "Incognito chat"))
        }
        if (screen == Screen.NEW_CHAT || screen == Screen.CHAT) root.addChatControls()
        else root.addVoiceMode(paused = screen == Screen.PAUSED)
        return ClaudeScreen(listOf(root))
    }

    private fun UiNode.addChatControls() {
        add(UiNode(label = "Attach", clickable = true, left = 60, top = 2200, right = 180, bottom = 2320))
        val voice =
            UiNode(clickable = true, left = 900, top = 2200, right = 1020, bottom = 2320, source = Control.VOICE)
        if (voiceButtonHasName) {
            voice.add(UiNode(label = "Voice Mode", left = 930, top = 2230, right = 990, bottom = 2290))
        }
        add(voice)
    }

    private fun UiNode.addVoiceMode(paused: Boolean) {
        val sheet = UiNode(clickable = !bannerIsButton, top = 1045, right = 1080, bottom = 2424)
        add(sheet)
        if (paused) {
            val card = UiNode(
                clickable = bannerIsButton, left = 56, top = 1403, right = 1025, bottom = 1555, source = Control.BANNER,
            )
            card.add(UiNode(BANNER, left = 181, top = 1430, right = 860, bottom = 1530))
            card.add(UiNode(label = "Dismiss", clickable = true, left = 925, top = 1452, right = 980, bottom = 1507))
            sheet.add(card)
        }
        sheet.add(UiNode(label = "Microphone", clickable = true, left = 461, top = 1987, right = 619, bottom = 2145))
        sheet.add(UiNode(label = "Voice model: Opus", clickable = true, left = 200, top = 2197, right = 442, bottom = 2323))
        sheet.add(
            UiNode(label = "Mute Claude\u2019s voice", clickable = true, left = 759, top = 2197, right = 885, bottom = 2323),
        )
        sheet.add(
            UiNode(
                label = if (endButtonHasName) "Stop" else "",
                clickable = true, left = 901, top = 2202, right = 1017, bottom = 2317, source = Control.END,
            ),
        )
    }

    // ---- sound ----

    private var musicStartedAt: Long? = null

    override val musicPlaying get() = music
    override val musicJustStarted get() = musicStartedAt?.let { now() - it < 2500 } ?: false
    override var promptPlaying = false
        private set
    override val callSound get() = handsFree && alive
    override val microphoneOpen get() = alive && screen != Screen.PAUSED
    override var onMusicStarted: () -> Unit = {}

    override fun claudeIsOn(on: Boolean) {}

    override fun interrupt(): Boolean {
        interruptions++
        if (screen == Screen.VOICE) show(Screen.PAUSED)
        return true
    }

    /** Android pauses the music while Claude has the audio and gives it back when Claude closes. */
    private fun takeAudio() {
        if (!music) return
        music = false
        musicWaits = true
    }

    fun startMusic() {
        music = true
        musicWaits = false
        musicStartedAt = now()
        later(0) { onMusicStarted() }
        if (claudeTakesBack && alive) {
            later(300) {
                if (alive && music) {
                    takeAudio()
                    cutOffs++
                }
            }
            return
        }
        if (carTakesBack) {
            later(300) {
                if (music && talk.state.value.phase == Talk.Phase.TALKING) {
                    music = false
                    cutOffs++
                }
            }
        }
        if (screen == Screen.VOICE && !hidden) show(Screen.PAUSED)
        later(musicDiesAfter) { if (alive) takeAudio() }
    }

    /** A spoken direction. */
    fun say(ms: Long) {
        promptPlaying = true
        if (screen == Screen.VOICE) show(Screen.PAUSED)
        later(ms) { promptPlaying = false }
    }

    // ---- the car ----

    override fun connected() = inCar
    override fun connectedNow() = inCar

    private companion object {
        const val BANNER = "Paused while another app is using audio. Tap to resume."
    }
}
