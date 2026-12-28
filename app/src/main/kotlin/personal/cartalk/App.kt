package personal.cartalk

import android.app.Application
import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import personal.cartalk.core.Coder
import personal.cartalk.core.Lists
import personal.cartalk.core.Options
import personal.cartalk.core.Recents
import personal.cartalk.core.Talk

/** Holds the one conversation that the tile, the setup screen and the helper share. Main thread only. */
class App : Application() {
    val phone by lazy { AndroidPhone(this) }
    val car by lazy { AndroidCar(this) }
    val options: Options by lazy { SavedOptions(this) }
    private val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    val ears by lazy { AndroidEars(this) }
    val talk by lazy {
        Talk(
            phone = phone,
            audio = AndroidAudio(this),
            car = car,
            options = options,
            scope = scope,
            now = SystemClock::elapsedRealtime,
            log = Report::add,
        )
    }
    val lists: Lists by lazy {
        Lists(phone, Recents(), scope, SystemClock::elapsedRealtime, idle = { !talk.busy && !coder.busy }, log = Report::add)
    }

    /** Code sessions, which have no voice mode of their own yet. */
    val coder: Coder by lazy {
        Coder(
            phone = phone,
            car = car,
            ears = ears,
            mouth = AndroidMouth(this),
            options = options,
            lists = lists,
            scope = scope,
            now = SystemClock::elapsedRealtime,
            log = Report::add,
        )
    }
}

val Context.app get() = applicationContext as App

private class SavedOptions(context: Context) : Options {
    private val prefs = context.getSharedPreferences("options", Context.MODE_PRIVATE)

    override var autoResume: Boolean
        get() = prefs.getBoolean("autoResume", true)
        set(on) = prefs.edit().putBoolean("autoResume", on).apply()

    override var readAloud: Boolean
        get() = prefs.getBoolean("readAloud", true)
        set(on) = prefs.edit().putBoolean("readAloud", on).apply()
}
