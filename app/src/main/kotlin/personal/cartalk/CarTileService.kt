package personal.cartalk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaDescription
import android.media.MediaMetadata
import android.media.browse.MediaBrowser.MediaItem
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.service.media.MediaBrowserService
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import personal.cartalk.core.Coder
import personal.cartalk.core.Kind
import personal.cartalk.core.Lists
import personal.cartalk.core.Talk
import personal.cartalk.core.Talk.Phase

/**
 * The tile on the car's screen. Android Auto shows sideloaded apps on a real car only if they are media apps, so this
 * is one, with two tabs, Chat and Code, and a pause button that ends the conversation. It never plays music.
 */
class CarTileService : MediaBrowserService() {
    private lateinit var tile: TileSession
    private val scope = MainScope()
    private val lists get() = app.lists

    override fun onCreate() {
        super.onCreate()
        tile = TileSession(this, app.talk, app.coder, app.lists)
        sessionToken = tile.token
        scope.launch {
            lists.recents.version.drop(1).collect {
                notifyChildrenChanged(CHAT_TAB)
                notifyChildrenChanged(CODE_TAB)
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        tile.release()
        super.onDestroy()
    }

    override fun onGetRoot(who: String, uid: Int, hints: Bundle?): BrowserRoot? {
        val allowed = who in CALLERS || who == packageName || uid == Process.SYSTEM_UID
        // "Recent" asks for something to resume after a restart. There is nothing.
        if (!allowed || hints?.getBoolean(BrowserRoot.EXTRA_RECENT) == true) return null
        Report.add("Car screen connected: $who")
        val style = Bundle()
        style.putBoolean("android.media.browse.CONTENT_STYLE_SUPPORTED", true)
        style.putInt("android.media.browse.CONTENT_STYLE_PLAYABLE_HINT", 1) // a list, so titles fit
        style.putInt("android.media.browse.CONTENT_STYLE_BROWSABLE_HINT", 1)
        return BrowserRoot(ROOT, style)
    }

    override fun onLoadChildren(parent: String, result: Result<List<MediaItem>>) {
        when (parent) {
            // Browsable items at the top are the car's tabs.
            ROOT -> result.sendResult(
                listOf(
                    item(CHAT_TAB, "Chat", null, R.drawable.ic_talk, MediaItem.FLAG_BROWSABLE),
                    item(CODE_TAB, "Code", null, R.drawable.art_code, MediaItem.FLAG_BROWSABLE),
                ),
            )
            CHAT_TAB -> result.sendResult(items(Kind.CHAT))
            CODE_TAB -> result.sendResult(items(Kind.CODE))
            // Opening "Refresh list" reads the list off Claude's screen, then shows it right there.
            CHAT_REFRESH, CODE_REFRESH -> {
                val kind = if (parent == CHAT_REFRESH) Kind.CHAT else Kind.CODE
                result.detach()
                lists.refresh(kind) { result.sendResult(items(kind, refresh = false)) }
            }
            else -> result.sendResult(emptyList())
        }
    }

    private fun items(kind: Kind, refresh: Boolean = true): List<MediaItem> {
        val recent = lists.recents.of(kind)
        val chat = kind == Kind.CHAT
        val art = if (chat) R.drawable.art_continue else R.drawable.art_code
        val list = mutableListOf(
            if (chat) item(NEW_CHAT, "New chat", "Voice mode", R.drawable.art_talk, MediaItem.FLAG_PLAYABLE)
            else item(NEW_CODE, "New code session", "Stopgap until Claude has live mode for code", R.drawable.art_code, MediaItem.FLAG_PLAYABLE),
        )
        if (chat && recent.isEmpty()) {
            list += item(CURRENT_CHAT, "Keep talking", "Last open chat", art, MediaItem.FLAG_PLAYABLE)
        }
        recent.forEach { title -> list += item(sessionId(kind, title), title, null, art, MediaItem.FLAG_PLAYABLE) }
        if (refresh) {
            val subtitle = if (recent.isEmpty()) "Reads your recent ones off the phone" else "Opens Claude on the phone"
            list += item(if (chat) CHAT_REFRESH else CODE_REFRESH, "Refresh list", subtitle, R.drawable.ic_talk, MediaItem.FLAG_BROWSABLE)
        }
        return list
    }

    private fun item(id: String, title: String, subtitle: String?, icon: Int, flag: Int): MediaItem {
        val description = MediaDescription.Builder()
            .setMediaId(id)
            .setTitle(title)
            .setSubtitle(subtitle)
            .setIconBitmap(picture(icon, 256))
        return MediaItem(description.build(), flag)
    }

    private companion object {
        const val ROOT = "root"
        const val CHAT_TAB = "chat"
        const val CODE_TAB = "code"
        const val CHAT_REFRESH = "chat:refresh"
        const val CODE_REFRESH = "code:refresh"
        val CALLERS = setOf(
            AndroidPhone.ANDROID_AUTO,
            "com.google.android.googlequicksearchbox",
            "com.google.android.mediasimulator",
        )
    }
}

private const val NEW_CHAT = "new"
private const val CURRENT_CHAT = "current"
private const val NEW_CODE = "code:new"
private const val CHAT_PREFIX = "chat:#"
private const val CODE_PREFIX = "code:#"

private fun sessionId(kind: Kind, title: String) = (if (kind == Kind.CHAT) CHAT_PREFIX else CODE_PREFIX) + title

/** Android's media controls and the conversation they operate, independent of the browser connection. */
internal class TileSession(
    context: Context,
    private val talk: Talk,
    private val coder: Coder? = null,
    private val lists: Lists? = null,
) {
    private val scope = MainScope()
    private val session = MediaSession(context, "TalkToClaude")
    private val connectedAt = SystemClock.elapsedRealtime()
    private var ignoredOnePlay = false
    private val newArt by lazy { context.picture(R.drawable.art_talk, 320) }
    private val currentArt by lazy { context.picture(R.drawable.art_continue, 320) }
    private val codeArt by lazy { context.picture(R.drawable.art_code, 320) }

    /** Which of the two the tile shows: the one started last. */
    private var codeMode = false
    val token: MediaSession.Token get() = session.sessionToken

    init {
        session.setCallback(Buttons())
        show()
        session.isActive = true
        scope.launch { talk.state.collect { show() } }
        coder?.let { scope.launch { it.state.collect { show() } } }
    }

    private fun show() {
        val code = coder?.state?.value
        if (codeMode && code != null) show(code) else show(talk.state.value)
    }

    fun release() {
        scope.cancel()
        session.release()
    }

    private fun show(state: Talk.State) {
        val (title, subtitle, playback) = when (state.phase) {
            Phase.STARTING -> Triple("Opening Claude", "One moment", PlaybackState.STATE_BUFFERING)
            Phase.TALKING -> Triple("Talking to Claude", "Press pause to stop", PlaybackState.STATE_PLAYING)
            Phase.PROBLEM -> Triple(TITLE, state.detail, PlaybackState.STATE_ERROR)
            Phase.STOPPING -> Triple(TITLE, state.detail, PlaybackState.STATE_PAUSED)
            Phase.IDLE -> if (state.detail.isEmpty()) return showPicker()
                else Triple(TITLE, state.detail, PlaybackState.STATE_PAUSED)
        }
        publish(if (state.fresh) NEW_CHAT else CURRENT_CHAT, title, subtitle, playback, if (state.fresh) newArt else currentArt)
    }

    private fun show(state: Coder.State) {
        val (title, playback) = when (state.phase) {
            Coder.Phase.STARTING -> "Opening Claude Code" to PlaybackState.STATE_BUFFERING
            Coder.Phase.LISTENING -> "Listening" to PlaybackState.STATE_PLAYING
            Coder.Phase.SENDING -> "Sending to Claude" to PlaybackState.STATE_PLAYING
            Coder.Phase.WORKING -> "Claude is working" to PlaybackState.STATE_PLAYING
            Coder.Phase.READING -> "Reading the reply" to PlaybackState.STATE_PLAYING
            Coder.Phase.PROBLEM -> TITLE to PlaybackState.STATE_ERROR
            Coder.Phase.IDLE -> if (state.detail.isEmpty()) return showPicker() else TITLE to PlaybackState.STATE_PAUSED
        }
        publish(NEW_CODE, title, state.detail, playback, codeArt)
    }

    /**
     * Nothing going on. No metadata and no playback state, so Android Auto opens on the Chat and Code tabs instead of
     * a player that only says "press play".
     */
    private fun showPicker() {
        session.setMetadata(null)
        session.setPlaybackState(
            PlaybackState.Builder().setActions(ACTIONS)
                .setState(PlaybackState.STATE_NONE, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f).build(),
        )
    }

    private fun publish(id: String, title: String, subtitle: String, playback: Int, art: Bitmap) {
        session.setMetadata(
            MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, id)
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, subtitle)
                .putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, -1)
                .build(),
        )
        val playbackState = PlaybackState.Builder()
            .setActions(ACTIONS)
            .setState(playback, PlaybackState.PLAYBACK_POSITION_UNKNOWN, 0f)
        if (playback == PlaybackState.STATE_ERROR) playbackState.setErrorMessage(subtitle)
        session.setPlaybackState(playbackState.build())
    }

    private inner class Buttons : MediaSession.Callback() {
        override fun onPlayFromMediaId(id: String, extras: Bundle?) {
            if (talk.busy || coder?.busy == true) return Report.add("Car: ignored a choice, Claude is already on")
            when {
                id == NEW_CHAT || id == CURRENT_CHAT -> chat(id, null)
                id.startsWith(CHAT_PREFIX) -> chat("a recent chat", id.removePrefix(CHAT_PREFIX))
                id == NEW_CODE -> code("a new code session", null)
                id.startsWith(CODE_PREFIX) -> code("a recent code session", id.removePrefix(CODE_PREFIX))
            }
        }

        // Titles are never logged.
        private fun chat(what: String, title: String?) {
            Report.add("Car: chose $what")
            codeMode = false
            title?.let { lists?.recents?.used(Kind.CHAT, it) }
            talk.start(fresh = what != CURRENT_CHAT, title = title)
            show()
        }

        private fun code(what: String, title: String?) {
            val coder = coder ?: return
            Report.add("Car: chose $what")
            codeMode = true
            coder.start(title)
            show()
        }

        override fun onPlayFromSearch(query: String?, extras: Bundle?) {
            if (coder?.busy == true) return
            Report.add("Car: asked for by voice")
            codeMode = false
            talk.start(fresh = true)
        }

        override fun onPlay() {
            if (coder?.busy == true) {
                Report.add("Car: play during a code session, skipping the reply")
                return coder.skip()
            }
            when {
                !ignoredOnePlay && SystemClock.elapsedRealtime() - connectedAt < IGNORE_PLAY_FOR -> {
                    ignoredOnePlay = true
                    Report.add("Car: ignored play just after connecting")
                }
                talk.state.value.phase == Phase.TALKING -> {
                    Report.add("Car: play during the conversation, resuming Claude")
                    talk.resumeNow()
                }
                !talk.plainPlayAllowed -> Report.add("Car: ignored play from ${who()}")
                else -> {
                    Report.add("Car: play from ${who()}")
                    codeMode = false
                    talk.start(fresh = true)
                }
            }
        }

        // The driver's button sends Pause even while the tile says "Opening Claude".
        override fun onPause() = end("pause")

        override fun onStop() = end("stop")

        private fun end(what: String) {
            if (coder?.busy == true) {
                Report.add("Car: $what from ${who()}, ending the code session")
                return coder.stop()
            }
            if (!talk.busy) return
            Report.add("Car: $what from ${who()}")
            talk.stop()
        }

        /** Which app sent the command, to tell the car apart from the phone's own media controls. */
        private fun who() = try {
            session.currentControllerInfo.packageName
        } catch (_: RuntimeException) {
            "unknown"
        }
    }

    private companion object {
        const val TITLE = "Talk to Claude"

        /** Android Auto can press play by itself when a drive starts. That must never start Claude. */
        const val IGNORE_PLAY_FOR = 3000

        const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_PLAY_PAUSE or PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_PLAY_FROM_MEDIA_ID or PlaybackState.ACTION_PLAY_FROM_SEARCH
    }
}

private fun Context.picture(id: Int, size: Int): Bitmap {
    val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
    val drawable = checkNotNull(getDrawable(id))
    drawable.setBounds(0, 0, size, size)
    drawable.draw(Canvas(bitmap))
    return bitmap
}
