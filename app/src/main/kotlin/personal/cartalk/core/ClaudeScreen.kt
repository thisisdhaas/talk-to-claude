package personal.cartalk.core

import java.util.Locale

/** Finds the few controls this app may press on Claude's screen. Always by wording, never by position alone. */
class ClaudeScreen(roots: List<UiNode> = emptyList()) {
    private val all = roots.flatMap { it.all() }
    private val voiceWindows by lazy {
        roots.filter { root -> root.all().any { voiceControl(clean(it.label)) != null } }
    }

    /** Claude isn't on the phone's screen. */
    val isEmpty get() = all.isEmpty()

    /** A deep link can briefly show the previous conversation, which also has a Voice Mode button. */
    val newChat: ClaudeScreen? by lazy {
        roots.firstOrNull { root ->
            val labels = root.all().map { clean(it.label) }.toSet()
            "talk with claude" in labels || ("ask claude" in labels && "incognito chat" in labels)
        }?.let { ClaudeScreen(listOf(it)) }
    }

    /** A chat behind the voice sheet can quote the banner. Require a separate control on the same compact card. */
    val banner: UiNode? by lazy {
        voiceWindows.asSequence().flatMap { it.all() }
            .filter { it.width > 0 && it.height > 0 && (isBanner(it.text) || isBanner(it.label)) }
            .filter { text ->
                text.andParents().take(5).takeWhile { it.height <= text.height * 3 }
                    .any { card -> card.all().any { it.isDismissFor(text, card) } }
            }
            .minByOrNull { it.area }
    }

    /** The control that starts voice mode. The lowest one wins, so a chat message can't be taken for it. */
    val voiceButton: UiNode? get() = lowest(VOICE)

    /** The control that leaves voice mode. Voice mode's own buttons sit along the bottom, so the lowest one wins. */
    val endButton: UiNode? get() = lowest(END)

    /** Voice mode is open, going by controls that only voice mode has. */
    val voiceOpen get() = voiceWindows.isNotEmpty()

    // ---- chats and code sessions by name ----

    /** The button that opens Claude's side menu. */
    val menuButton: UiNode? get() = all.firstOrNull { it.clickable && it.enabled && clean(it.label) in MENU }

    /**
     * The chats under "Recents" in Claude's side menu, newest first, or null when the menu isn't showing. Titles may be
     * shown to the driver and kept in memory, never logged.
     */
    val recentChats: List<String>? by lazy {
        val header = all.firstOrNull { clean(it.text) in RECENTS || clean(it.label) in RECENTS } ?: return@lazy null
        rows().filter { it.first.top >= header.bottom }.map { it.second }.distinct().take(MAX_RECENTS)
    }

    /** The sessions on Claude Code's screen, newest first. Only meaningful while that screen is showing. */
    val codeSessions: List<String> by lazy {
        val box = composer
        rows().filter { box == null || it.first.bottom <= box.top }.map { it.second }.distinct().take(MAX_RECENTS)
    }

    /** The row whose title is [title], as found in [recentChats] or [codeSessions]. */
    fun item(title: String): UiNode? = rows().firstOrNull { it.second == title }?.first

    /** List rows: wide clickable elements with a title that isn't one of Claude's own controls or menu entries. */
    private fun rows(): List<Pair<UiNode, String>> {
        val width = all.maxOfOrNull { it.right } ?: return emptyList()
        return all.filter { it.clickable && it.enabled && !it.editable && it.width * 2 >= width && it.height > 0 }
            .filter { row -> row.parent?.andParents()?.none { it.clickable && it.width * 2 >= width } ?: true }
            .mapNotNull { row ->
                val title = row.all().map { it.text.trim() }.firstOrNull { it.isNotEmpty() }
                    ?: row.label.trim().takeIf { it.isNotEmpty() }
                    ?: return@mapNotNull null
                if (clean(title) in NOT_A_TITLE || row.controlName() != null) null else row to title
            }
    }

    // ---- writing in a chat ----

    /** The message box. The lowest one wins, as in [voiceButton]. */
    val composer: UiNode? get() = all.filter { it.editable && it.enabled }.maxByOrNull { it.centerY }

    val sendButton: UiNode? get() = lowest(SEND)

    /** Claude is still answering, going by its stop control. Voice mode isn't open in a code session. */
    val working: Boolean get() = !voiceOpen && all.any { clean(it.label) in WORKING }

    /** Every piece of text on the screen in reading order, without the message box. For reading replies aloud. */
    val texts: List<String> by lazy {
        all.filter { !it.editable && it.text.isNotBlank() }.map { it.text.trim() }.toList()
    }

    /** Only fixed control names may reach the report or Android log. Labels can contain chat titles. */
    fun describeButtons(): String = buildString {
        appendLine("  New chat: ${newChat != null}, voice: $voiceOpen, resume banner: ${banner != null}")
        for (node in all) {
            val name = node.controlName() ?: if (node.clickable) "(unknown)" else continue
            appendLine("  [${node.left},${node.top} ${node.width}x${node.height}] $name")
        }
        appendLine("  Menu: ${menuButton != null}, recents: ${recentChats?.size}, rows: ${rows().size}")
        appendLine("  Message box: ${composer != null}, send: ${sendButton != null}, working: $working")
    }

    private fun lowest(names: Set<String>): UiNode? =
        all.filter { clean(it.label) in names || clean(it.text) in names }
            .mapNotNull { node -> node.andParents().take(4).firstOrNull { it.clickable }?.takeIf { it.enabled } }
            .maxWithOrNull(compareBy({ it.centerY }, { it.centerX }))

    companion object {
        /** "Voice Mode" sits in a chat's message box; "Talk with Claude" on the home screen. */
        private val VOICE =
            setOf("voice mode", "talk with claude", "start voice mode", "use voice mode", "voice chat")
        private val END = setOf(
            "stop", "stop voice mode", "stop voice", "end", "end voice mode", "end voice", "end voice chat",
            "end conversation", "end chat", "exit", "exit voice mode", "leave voice mode", "close voice mode",
            "close voice", "close",
        )
        private val MENU = setOf(
            "open menu", "menu", "open navigation drawer", "navigation drawer", "open drawer", "open sidebar",
            "sidebar", "show menu", "main menu",
        )
        private val RECENTS = setOf("recents", "recent", "recent chats")
        private val SEND = setOf("send", "send message", "submit", "send prompt")
        private val WORKING = setOf("stop response", "stop generating", "stop", "interrupt", "stop claude")

        /** Side menu and Code screen entries that look like list rows but aren't chats or sessions. */
        private val NOT_A_TITLE = setOf(
            "new chat", "chats", "projects", "artifacts", "code", "settings", "recents", "recent", "starred",
            "new session", "new task", "search", "help", "upgrade", "view all", "see all", "show more",
        )
        const val MAX_RECENTS = 5

        // The suffix can include the selected model or other variable text. Never log it.
        private fun voiceControl(label: String): String? = when {
            label == "audio output" -> "Audio output"
            label.startsWith("voice model") -> "Voice model"
            label.startsWith("mute claude") -> "Mute Claude"
            label.startsWith("unmute claude") -> "Unmute Claude"
            else -> null
        }

        /**
         * The element to press for the banner, or null to touch the banner's own text instead. A clickable parent
         * counts only if it is about the banner's size: pressing a whole sheet would do something else.
         */
        fun bannerButton(banner: UiNode): UiNode? =
            banner.andParents().take(5)
                .firstOrNull { it.clickable && it.enabled && it.height <= maxOf(banner.height * 3, 1) }

        private fun isBanner(s: String): Boolean {
            val text = clean(s)
            return text.length <= 90 && "tap to resume" in text && ("paused" in text || "audio" in text)
        }

        private fun UiNode.isDismissFor(message: UiNode, card: UiNode): Boolean {
            if (this === message || this === card) return false
            if (clean(label) == "dismiss") return true
            // Some versions expose the close icon only as a small button beside the pause message.
            return clickable && enabled && width in 1..card.height && height in 1..card.height &&
                left >= message.right && right <= card.right && centerY in message.top..message.bottom
        }

        private val whitespace = Regex("\\s+")
        private fun clean(s: String) = s.trim().lowercase(Locale.ROOT).replace(whitespace, " ")

        private val UiNode.area get() = width.toLong() * height

        private fun UiNode.controlName(): String? = when (val name = clean(label)) {
            in VOICE -> "Voice mode"
            in END -> "End"
            "attach" -> "Attach"
            "microphone" -> "Microphone"
            "dismiss" -> "Dismiss"
            "ask claude" -> "Ask Claude"
            "incognito chat" -> "Incognito chat"
            "settings" -> "Settings"
            "add files and more" -> "Add files and more"
            "copy message" -> "Copy message"
            "good response" -> "Good response"
            "bad response" -> "Bad response"
            in MENU -> "Menu"
            in SEND -> "Send"
            else -> voiceControl(name)
        }
    }
}
