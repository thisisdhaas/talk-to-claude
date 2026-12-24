package personal.cartalk.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** The two kinds of conversation the car offers, each on its own screen. */
enum class Kind { CHAT, CODE }

/**
 * The last few chats and code sessions, as Claude's own screens listed them. Kept in memory only: titles are never
 * logged or saved, and they're gone when Android stops the app.
 */
class Recents {
    private val lists = mutableMapOf(Kind.CHAT to emptyList<String>(), Kind.CODE to emptyList())
    private val _version = MutableStateFlow(0)

    /** Goes up whenever a list changes. */
    val version: StateFlow<Int> = _version.asStateFlow()

    fun of(kind: Kind): List<String> = lists.getValue(kind)

    /** Claude showed this list, newest first. */
    fun saw(kind: Kind, titles: List<String>) {
        val next = titles.distinct().take(ClaudeScreen.MAX_RECENTS)
        if (next.isEmpty() || next == lists[kind]) return
        lists[kind] = next
        _version.value++
    }

    /** The driver just picked this one, so it's now the newest. */
    fun used(kind: Kind, title: String) {
        val next = (listOf(title) + of(kind).filter { it != title }).take(ClaudeScreen.MAX_RECENTS)
        if (next == lists[kind]) return
        lists[kind] = next
        _version.value++
    }
}

/**
 * Keeps [Recents] filled. It reads the lists whenever Claude happens to show them, and [refresh] brings them up on
 * purpose. [idle] says whether nothing else is using Claude right now.
 */
class Lists(
    private val phone: Phone,
    val recents: Recents,
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val idle: () -> Boolean,
    private val log: (String) -> Unit,
) {
    private var lastLook = Long.MIN_VALUE
    private var refreshing: Job? = null
    private var expectCode = false
    private var expectCodeUntil = Long.MIN_VALUE

    val busy get() = refreshing?.isActive == true

    /** Claude's screen changed. Look at most every so often: reading the screen isn't free. */
    fun claudeChanged() {
        if (busy || now() - lastLook < LOOK_EVERY) return
        lastLook = now()
        look(phone.claudeScreen())
    }

    /** A code session screen is about to show, so a list there is the code list. Set by [Coder]. */
    fun codeScreenComing() {
        expectCode = true
        expectCodeUntil = now() + 15_000
    }

    fun look(screen: ClaudeScreen) {
        screen.recentChats?.let { recents.saw(Kind.CHAT, it) }
        if (expectCode && now() < expectCodeUntil && screen.composer != null && screen.recentChats == null) {
            recents.saw(Kind.CODE, screen.codeSessions)
        }
    }

    /** Opens Claude on the phone to read one list. The driver asked for it from the car. */
    fun refresh(kind: Kind, done: () -> Unit = {}) {
        if (busy || !idle() || !phone.helperOn || phone.locked) {
            log("Not refreshing the list now")
            return done()
        }
        log("Refreshing the ${kind.name.lowercase()} list")
        refreshing = scope.launch {
            try {
                read(kind)
            } finally {
                done()
            }
        }
    }

    private suspend fun read(kind: Kind) {
        if (kind == Kind.CODE) codeScreenComing()
        if (!phone.open(if (kind == Kind.CHAT) Opening.CURRENT_CHAT else Opening.CODE)) return
        val started = now()
        var menuPressedAt: Long? = null
        while (now() - started < REFRESH_FOR) {
            delay(400)
            val screen = phone.claudeScreen()
            if (screen.isEmpty || now() - started < 1200) continue
            when (kind) {
                Kind.CHAT -> {
                    val list = screen.recentChats
                    if (list != null && list.isNotEmpty()) {
                        recents.saw(kind, list)
                        log("Read ${list.size} recent chats")
                        phone.goBack() // close the side menu again
                        return
                    }
                    val menu = screen.menuButton
                    if (menu != null && (menuPressedAt == null || now() - menuPressedAt > 2500)) {
                        menuPressedAt = now()
                        phone.press(menu)
                    }
                }
                Kind.CODE -> {
                    val list = screen.codeSessions
                    if (list.isNotEmpty() && now() - started > 2500) {
                        recents.saw(kind, list)
                        log("Read ${list.size} code sessions")
                        return
                    }
                }
            }
        }
        log("Couldn't find the list. Buttons:\n" + phone.claudeScreen().describeButtons())
    }

    private companion object {
        const val LOOK_EVERY = 1500L
        const val REFRESH_FOR = 9000L
    }
}

/**
 * Gets from wherever Claude is to the chat or session called [title]: opens the side menu if the row isn't showing,
 * then presses the row. Call [step] on every look at the screen until it returns true.
 */
class Finder(private val phone: Phone, private val now: () -> Long, private val log: (String) -> Unit, val title: String) {
    private var menuPressedAt: Long? = null
    private var menuPresses = 0

    /** True once the row was pressed. */
    fun step(screen: ClaudeScreen): Boolean {
        screen.item(title)?.let { row ->
            if (phone.press(row)) {
                log("Opened the chosen conversation")
                return true
            }
        }
        val menu = screen.menuButton ?: return false
        if (menuPresses >= 3 || menuPressedAt?.let { now() - it < 2500 } == true) return false
        menuPresses++
        menuPressedAt = now()
        log("Opening Claude's menu to find the conversation")
        phone.press(menu)
        return false
    }
}
