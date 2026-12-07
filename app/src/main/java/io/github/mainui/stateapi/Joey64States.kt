package io.github.mainui.stateapi

import android.app.Activity
import android.os.Handler
import android.os.Looper
import com.joeysretro.joey64.NativeBridge
import com.joeysretro.joey64.achievements.RaHardcore
import com.joeysretro.joey64.states.GameStates
import com.joeysretro.joey64.states.StateFormat
import com.joeysretro.joey64.states.StateSlots
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Joey64's side of the MainUI State API ([MainUIStateApi]). MainUI's slots 0-9 are Joey64's Slots 1-10 (its pause
 * menu's, under RetroArch's names), saved and loaded as its save and load hotkeys do; MainUI's resume state is a file
 * of its own, files/mainui/<save name>.state, apart from Joey64's auto save states. Saves and loads run on Joey64's
 * state thread, after its own. The core takes and loads states between frames, also while paused, so Joey64's own
 * pause (its menu, the Pause hotkey) needn't be lifted for them. No states in a netplay room, no loads in Hardcore.
 */
object Joey64States : MainUIStateApi.Emulator {
    private class Game(
        val activity: Activity,
        val states: GameStates,
        val stateThread: Handler,
        /** Quitting, or the game screen going away. */
        val closing: () -> Boolean,
        /** In a netplay room. */
        val inRoom: () -> Boolean,
        /** The game may run now: in front, not held by Joey64's own pause (main thread). */
        val mayRun: () -> Boolean,
    )

    private const val TIMEOUT_MS = 10_000
    /** A save waits for Joey64's own quit save still being written (GameStates.WRITE_WAIT_MS) first. */
    private const val STATE_THREAD_WAIT_MS = 90_000L

    @Volatile private var game: Game? = null
    /** MainUI's pause took effect (not one Joey64 holds). */
    @Volatile private var pausedByMainUi = false

    /** The game is up (MainActivity.startStates), on the main thread. */
    fun attach(activity: Activity, states: GameStates, stateThread: Handler, closing: () -> Boolean, inRoom: () -> Boolean, mayRun: () -> Boolean) {
        game = Game(activity, states, stateThread, closing, inRoom, mayRun)
        pausedByMainUi = false
        MainUIStateApi.attach(this)
    }

    /** [activity]'s game screen is going away. */
    fun detach(activity: Activity) {
        if (game?.activity !== activity) return
        game = null
        pausedByMainUi = false
        MainUIStateApi.detach(this)
    }

    override fun isRunning(): Boolean = game?.let { !it.closing() } ?: false

    override fun isReady(): Boolean = isRunning() && NativeBridge.framesRun() > 0

    override fun slotCount(): Int = StateSlots.COUNT

    private fun joeySlot(slot: Int) = slot + 1

    private fun usable(): Game {
        val g = game?.takeIf { !it.closing() } ?: throw IllegalStateException("no game is running")
        if (g.inRoom()) throw IllegalStateException("Joey64 has no save states in a netplay room")
        return g
    }

    private fun resumeFile(g: Game) = File(File(g.activity.filesDir, "mainui"), g.states.saveName + ".state")

    override fun save(slot: Int): String {
        val g = usable()
        return onStateThread(g) {
            if (slot == MainUIStateApi.RESUME_SLOT) {
                val data = NativeBridge.saveState(TIMEOUT_MS) ?: throw IllegalStateException("the core gave no state")
                // (The same thread's saveState: the achievements' progress and a VRU game's word list of that moment.)
                val achv = NativeBridge.stateProgress()
                val vru = NativeBridge.stateVru()
                val f = resumeFile(g)
                f.parentFile?.mkdirs()
                val part = File(f.path + ".part")
                part.writeBytes(StateFormat.wrap(data, achv, vru = vru))
                if (!part.renameTo(f)) { part.delete(); throw IOException("couldn't write ${f.name}") }
                f.absolutePath
            } else {
                val n = joeySlot(slot)
                if (!g.states.save(n)) throw IllegalStateException("Slot $n wasn't saved")
                StateSlots.fileName(g.states.saveName, n)
            }
        }
    }

    override fun load(slot: Int) {
        val g = usable()
        if (RaHardcore.on()) throw IllegalStateException("Joey64 loads no states in Hardcore")
        onStateThread<Unit>(g) {
            if (slot == MainUIStateApi.RESUME_SLOT) {
                val f = resumeFile(g)
                val parts = (if (f.isFile) StateFormat.read(f.readBytes()) else null) ?: throw IllegalStateException("there is no resume state")
                if (!NativeBridge.loadState(parts.mem, parts.achv, parts.vru, TIMEOUT_MS)) throw IllegalStateException("the core didn't take the resume state")
            } else {
                val n = joeySlot(slot)
                // Undoable, as a load by hand (Undo load state goes back).
                if (!g.states.load(n, undoable = true)) throw IllegalStateException("Slot $n didn't load")
            }
        }
    }

    override fun slotTime(slot: Int): Long {
        val g = game ?: return 0
        if (slot == MainUIStateApi.RESUME_SLOT) return resumeFile(g).let { if (it.isFile) it.lastModified() else 0L }
        // (A data folder through Android's storage access may give no date: there all the same.)
        return g.states.savedAt(joeySlot(slot))?.coerceAtLeast(1L) ?: 0L
    }

    override fun pause(): Boolean {
        val g = game ?: return false
        // Still on its way after the wait: it takes effect once the main thread gets to it.
        return onMain(g) {
            if (!pausedByMainUi && g.mayRun()) {
                NativeBridge.pause(true)
                pausedByMainUi = true
            }
            // (Not running already: Joey64's own pause, or the background, holds it.)
            true
        } ?: true
    }

    override fun resume() {
        val g = game ?: return
        onMain<Unit>(g) {
            if (pausedByMainUi) {
                pausedByMainUi = false
                if (g.mayRun()) NativeBridge.pause(false)
            }
        }
    }

    /** [job] on Joey64's main thread, as its own pauses are; null if it hasn't run within 1.5 s. */
    private fun <T> onMain(g: Game, job: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return job()
        val done = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        g.activity.runOnUiThread {
            try { result = job() } catch (t: Throwable) { error = t } finally { done.countDown() }
        }
        if (!done.await(1500, TimeUnit.MILLISECONDS)) return null
        error?.let { throw it }
        return result
    }

    /** [job] on Joey64's state thread, behind its own saves and loads. */
    private fun <T> onStateThread(g: Game, job: () -> T): T {
        val done = CountDownLatch(1)
        var result: T? = null
        var error: Throwable? = null
        if (!g.stateThread.post { try { result = job() } catch (t: Throwable) { error = t } finally { done.countDown() } }) {
            throw IllegalStateException("the game is closing")
        }
        if (!done.await(STATE_THREAD_WAIT_MS, TimeUnit.MILLISECONDS)) throw IllegalStateException("Joey64 was busy with its own saves")
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
