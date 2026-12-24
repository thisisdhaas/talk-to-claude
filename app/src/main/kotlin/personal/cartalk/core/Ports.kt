package personal.cartalk.core

/** The ways this app opens Claude. [CODE] opens Claude Code's list of sessions. */
enum class Opening { NEW_CHAT, CURRENT_CHAT, ASSISTANT, CODE }

/** The phone and the Claude app on it. */
interface Phone {
    val claudeInstalled: Boolean
    val claudeIsAssistant: Boolean

    /** The accessibility helper is on. Without it Claude's screen can't be read or pressed. */
    val helperOn: Boolean

    /** Locked with a PIN, pattern or fingerprint. */
    val locked: Boolean
    val screenOn: Boolean

    /** What Claude is showing now. Empty when Claude isn't on the screen or the helper is off. */
    fun claudeScreen(): ClaudeScreen

    /** False if the control was already gone. */
    fun press(node: UiNode): Boolean

    /** Touches the middle of an element, for text that responds to touch but isn't marked as a button. */
    fun touch(node: UiNode): Boolean

    /** Replaces what a text box holds. False if Android refused. */
    fun type(node: UiNode, text: String): Boolean
    fun goBack()

    /** Brings Claude up. [Talk.handedOff] reports how that went. False if Android refused right away. */
    fun open(how: Opening): Boolean
    fun keepAwake(on: Boolean)
}

/** What is playing and recording on the phone. Android doesn't say which app any of it belongs to. */
interface Audio {
    val musicPlaying: Boolean

    /** A music app started playing within the last few seconds, even if it has been stopped again since. */
    val musicJustStarted: Boolean

    /** A spoken direction is playing. */
    val promptPlaying: Boolean

    /** A call-type sound is open. Claude's voice mode keeps one open over a car's hands-free. */
    val callSound: Boolean
    val microphoneOpen: Boolean

    /** A real phone call is ringing or running. */
    val inPhoneCall: Boolean

    /** Called the moment a music app starts. */
    var onMusicStarted: () -> Unit

    /** Whether a conversation is running, so Claude's own sound isn't taken for music. */
    fun claudeIsOn(on: Boolean)

    /** Takes the audio for a moment. Claude answers that by pausing itself. */
    fun interrupt(): Boolean
}

/** Whether the phone is connected to Android Auto. */
interface Car {
    /** May be up to three seconds old. */
    fun connected(): Boolean

    fun connectedNow(): Boolean
}

interface Options {
    /** Press "Tap to resume" for the driver. */
    var autoResume: Boolean

    /** Read Claude's replies aloud in code sessions. */
    var readAloud: Boolean
}

/** What one stretch of listening heard. */
sealed interface Heard {
    data class Words(val text: String) : Heard

    /** Nobody spoke before the recognizer gave up waiting. */
    data object Nothing : Heard
    data class Failed(val why: String) : Heard
}

/** Speech recognition, for dictating to code sessions. */
interface Ears {
    /** The microphone permission is granted and a recognizer exists. */
    val ready: Boolean

    /** Listens until a pause. [partial] gets the words so far, for the car's screen. */
    suspend fun listen(partial: (String) -> Unit): Heard

    /** The session is over: let go of the microphone. Android won't give it back until the next session. */
    fun release()
}

/** Text to speech. */
interface Mouth {
    /** Returns once it has been said, or [hush] cut it short. */
    suspend fun say(text: String)
    fun hush()
}
