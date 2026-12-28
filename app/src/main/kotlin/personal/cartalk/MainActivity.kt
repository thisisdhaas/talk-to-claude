package personal.cartalk

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import personal.cartalk.core.Coder
import personal.cartalk.core.Kind
import personal.cartalk.core.Talk.Phase

/** Setup checklist, a test button and the problem report. */
class MainActivity : Activity() {
    private val scope = MainScope()
    private var refreshing: Job? = null
    private val talk by lazy { app.talk }
    private lateinit var checks: TextView
    private lateinit var status: TextView
    private lateinit var testButton: Button
    private lateinit var codeButton: Button
    private lateinit var codeStatus: TextView

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
        }
        val scroll = ScrollView(this).apply {
            addView(page)
            setOnApplyWindowInsetsListener { view, insets ->
                @Suppress("DEPRECATION") // the replacement needs Android 11
                view.setPadding(0, insets.systemWindowInsetTop, 0, insets.systemWindowInsetBottom)
                insets
            }
        }
        setContentView(scroll)
        page.fill()
    }

    private fun LinearLayout.fill() {
        addView(text("Talk to Claude", 28, bold = true))
        addView(
            text(
                "Opens the Claude app's voice mode from your car's screen and presses \"Tap to resume\" for you. " +
                    "No internet access, no account.",
            ),
        )
        addView(
            text(
                "The car shows two tabs. Chat: a new chat or one of your recent ones, in Claude's voice mode. " +
                    "Code: a new or recent Claude Code session. Speak, then say \"done\" or pause, and the app " +
                    "types it into Claude, sends it and reads the reply aloud.",
                14,
            ),
        )
        addView(
            text(
                "The Code tab is a stopgap. Claude has no live voice mode for code sessions yet; once it does, " +
                    "this part of the app goes away and code sessions use Claude's own voice mode.",
                14,
                bold = true,
            ),
        )

        addView(heading("Setup"))
        checks = text("").also(::addView)
        addView(button("Turn on the helper") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        addView(
            text(
                "Turn on \"Use Talk to Claude\" and leave the shortcut off. The shortcut's floating button switches " +
                    "the helper off when you press or remove it.",
                14,
            ),
        )
        addView(
            text(
                "If the switch is greyed out: open App info below, tap the three dots, then Allow restricted " +
                    "settings. Come back and try again.",
                14,
            ),
        )
        addView(
            button("App info") {
                val app = Uri.fromParts("package", packageName, null)
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, app))
            },
        )

        addView(button("Allow the microphone") { requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1) })
        addView(text("Only for code sessions. Speech is recognized on the phone where Android supports it.", 14))

        addView(heading("Try it here first"))
        status = text("").also(::addView)
        testButton = button("") { if (talk.busy) talk.stop() else talk.start(fresh = true) }.also(::addView)
        codeStatus = text("").also(::addView)
        codeButton = button("") { if (app.coder.busy) app.coder.stop() else app.coder.start(null) }.also(::addView)
        addView(button("Read my recent chats") { app.lists.refresh(Kind.CHAT) })
        addView(button("Read my recent code sessions") { app.lists.refresh(Kind.CODE) })

        addView(heading("Options"))
        addView(toggle("Press \"Tap to resume\" for me", app.options.autoResume) { app.options.autoResume = it })
        addView(toggle("Read code session replies aloud", app.options.readAloud) { app.options.readAloud = it })

        addView(heading("Something wrong?"))
        addView(
            text(
                "The report includes app and phone versions, what the helper did and which controls it recognized. " +
                    "Read it before you share it.",
                14,
            ),
        )
        addView(button("Share report") { share() })
    }

    override fun onResume() {
        super.onResume()
        refreshing = scope.launch {
            launch { talk.state.collect { show() } }
            launch { app.coder.state.collect { show() } }
            // The checklist changes without telling us.
            while (true) {
                show()
                delay(2000)
            }
        }
    }

    override fun onPause() {
        refreshing?.cancel()
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show() {
        fun mark(ok: Boolean) = if (ok) "✓" else "✗"
        checks.text = listOf(
            "${mark(app.phone.claudeInstalled)}  Claude app installed",
            "${mark(app.phone.helperOn)}  Helper turned on",
            "${mark(app.ears.permitted)}  Microphone allowed (code sessions)",
            if (app.ears.onDevice) "✓  Speech recognized on the phone" else "–  Speech goes to the phone's speech service",
            if (app.car.connected()) "✓  Connected to Android Auto" else "–  Not connected to Android Auto",
        ).joinToString("\n")
        val state = talk.state.value
        status.text = when (state.phase) {
            Phase.STARTING -> "Opening Claude"
            Phase.TALKING -> "Talking to Claude"
            Phase.STOPPING -> "Stopping Claude"
            Phase.PROBLEM -> state.detail
            Phase.IDLE -> state.detail.ifEmpty { "Ready" }
        }
        testButton.text = if (state.busy) "Stop" else "Talk to Claude"
        val code = app.coder.state.value
        codeStatus.text = when (code.phase) {
            Coder.Phase.IDLE -> code.detail.ifEmpty { "Code session: ready" }
            Coder.Phase.PROBLEM -> code.detail
            else -> "Code session: ${code.phase.name.lowercase()}. ${code.detail}"
        }
        codeButton.text = if (code.busy) "Stop the code session" else "Start a code session"
    }

    private fun share() {
        fun version(name: String) = app.phone.versionOf(name) ?: "not found"
        val report = """
            |Talk to Claude ${version(packageName)}
            |Phone ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.ID})
            |Claude ${version(AndroidPhone.CLAUDE)}
            |Android Auto ${version(AndroidPhone.ANDROID_AUTO)}
            |Claude is the assistant: ${app.phone.claudeIsAssistant}
            |
            |
        """.trimMargin() + Report.text()
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, report)
        startActivity(Intent.createChooser(send, "Share report"))
    }

    private fun text(content: String, size: Int = 16, bold: Boolean = false) = TextView(this).apply {
        text = content
        textSize = size.toFloat()
        setLineSpacing(0f, 1.2f)
        setPadding(0, dp(4), 0, dp(8))
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun heading(content: String) = text(content, 20, bold = true).apply { setPadding(0, dp(24), 0, dp(4)) }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 16f
        minHeight = dp(52)
        gravity = Gravity.CENTER
        setOnClickListener { onClick() }
    }

    private fun toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) = Switch(this).apply {
        text = label
        textSize = 16f
        minHeight = dp(52)
        isChecked = on
        setOnCheckedChangeListener { _, checked -> onChange(checked) }
    }

    private fun dp(value: Int) = Math.round(value * resources.displayMetrics.density)
}
