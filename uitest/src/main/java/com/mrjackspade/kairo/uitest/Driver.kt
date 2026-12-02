package com.mrjackspade.kairo.uitest

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.mrjackspade.kairo.frontend.GameProbe
import com.mrjackspade.kairo.frontend.KairoActivity
import com.mrjackspade.kairo.frontend.TestAttributes

/**
 * Drives the app as a player would, Selenium-style: it finds elements by selector in every window
 * of the app (both screens of a dual-screen device), touches them where they are at that moment,
 * and sends controller and keyboard input through the system's input path. Every action is
 * logged. Elements are looked up again for every action, so none can go stale.
 */
class Driver(val instrumentation: Instrumentation, val log: TestLog) {
    val expect = Expect(log)

    /** Runs [block] on the main thread and returns its result; its failure fails the caller. */
    fun <T> onMain(block: () -> T): T {
        // Already there, as when a block reads roots(): runOnMainSync refuses the main thread.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return checkNotNull(result).getOrThrow()
    }

    /** The root view of every window the app shows, on every display, bottom to top. */
    fun roots(): List<View> = onMain { WindowRoots.attached() }

    /**
     * The name of every page still on a page stack, shown or not. find() sees only what the player
     * sees, and a page under another is hidden; this says whether it is still open to return to.
     */
    fun openPages(): List<String> = onMain {
        WindowRoots.attached()
            .flatMap { Views.descendants(it) }
            .filter { TestAttributes.id(it) == TestAttributes.PAGE }
            .mapNotNull { TestAttributes.key(it) }
            .toList()
    }

    /** An element the selector finds anywhere in the app. */
    fun find(by: By) = Element(this, listOf(Element.Step(by)))

    /** An element inside the page named [name], such as "Machine" or "flyout". */
    fun page(name: String) = Element(this, listOf(Element.Step(By.page(name))))

    /**
     * The views [path] selects: each selector searches below the views the previous one found.
     * Only present views count (Views.present); they are returned in drawing order, so the topmost comes last.
     * Main thread only.
     */
    internal fun resolve(path: List<By>): List<View> = resolveSteps(path.map { Element.Step(it) })

    /** [resolve] for steps that may each keep one match by index. Main thread only. */
    internal fun resolveSteps(path: List<Element.Step>): List<View> {
        var scopes = WindowRoots.attached()
        for ((depth, step) in path.withIndex()) {
            val matches = scopes.flatMap { scope ->
                // A scope does not match itself again; the first selector may match a window's root.
                Views.descendants(scope).drop(if (depth == 0) 0 else 1).filter { Views.present(it) && step.by.matches(it) }.toList()
            }.distinct()
            scopes = step.index?.let { listOfNotNull(matches.getOrNull(it)) } ?: matches
            if (scopes.isEmpty()) return emptyList()
        }
        return scopes
    }

    /**
     * Waits for [what] to hold, as [Patience] allows. [condition] runs on the test thread, so it may
     * use elements and [onMain]; it must not touch views itself.
     */
    fun waitUntil(what: String, condition: () -> Boolean) {
        log.step("wait", what)
        Patience.until(log, what, condition)
    }

    /** Every text the app shows now, in every window, as the player could read it. */
    fun visibleTexts(): List<String> = onMain {
        WindowRoots.attached().flatMap(Views::texts)
    }

    /**
     * Waits until the main thread has run everything queued before now, as after an action. It
     * does not wait for the queue to empty (waitForIdleSync), which never happens while a view lays
     * itself out on every frame: that hung the whole run; MenuTests counts layouts instead.
     */
    fun idle() = instrumentation.runOnMainSync {}

    /**
     * Waits until the main thread has begun [count] more frames: a layout or scroll the views were
     * told of before has been drawn by the last of them.
     */
    fun awaitUiFrames(count: Int = 2) {
        val left = java.util.concurrent.atomic.AtomicInteger(count)
        onMain {
            val choreographer = android.view.Choreographer.getInstance()
            choreographer.postFrameCallback(object : android.view.Choreographer.FrameCallback {
                override fun doFrame(frameTimeNanos: Long) {
                    if (left.decrementAndGet() > 0) choreographer.postFrameCallback(this)
                }
            })
        }
        waitUntil("the screen to draw $count frames") { left.get() <= 0 }
    }

    /**
     * How many times the app's windows were laid out over [millis] of the test thread's time. A
     * settled page is laid out only when something on it changes.
     */
    fun layoutsDuring(millis: Long): Int {
        var count = 0
        val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener { count++ }
        val observed = onMain {
            WindowRoots.attached().onEach {
                it.viewTreeObserver.addOnGlobalLayoutListener(listener)
            }
        }
        SystemClock.sleep(millis)
        return onMain {
            observed.forEach { it.viewTreeObserver.removeOnGlobalLayoutListener(listener) }
            count
        }.also { log.step("measure", "$it layouts in $millis ms") }
    }

    // Touch -----------------------------------------------------------------------------------

    /**
     * Where a tap on [view] lands: its display and its centre on that display, and the touches its
     * window had received before it ([touches], [before]). Main thread only.
     */
    internal class TapPoint(val display: Int, val x: Int, val y: Int, val touches: TouchCount, val before: Int)

    internal fun tapPoint(view: View): TapPoint {
        val origin = IntArray(2)
        view.getLocationOnScreen(origin)
        val touches = touchCount(view)
        return TapPoint(checkNotNull(view.display) { "${Views.describe(view)} is on no display" }.displayId,
            origin[0] + view.width / 2, origin[1] + view.height / 2, touches, touches.ends)
    }

    /**
     * Counts the touches an activity's window receives: `input tap` returns before the app has the
     * touch, so a tap waits for its own end to arrive, or the next step would see the screen as it
     * was before the tap (a page it opened not there yet).
     */
    internal class TouchCount(private val original: android.view.Window.Callback) : android.view.Window.Callback by original {
        @Volatile var ends = 0
            private set

        override fun dispatchTouchEvent(event: MotionEvent): Boolean {
            val handled = original.dispatchTouchEvent(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) ends++
            return handled
        }
    }

    /** The [TouchCount] of [view]'s window, installed on its activity the first time. Main thread only. */
    private fun touchCount(view: View): TouchCount {
        val registry = ActivityLifecycleMonitorRegistry.getInstance()
        val activity = listOf(Stage.RESUMED, Stage.PAUSED, Stage.STARTED, Stage.STOPPED).asSequence()
            .flatMap { registry.getActivitiesInStage(it).asSequence() }
            .firstOrNull { it.window.decorView === view.rootView }
            ?: error("${Views.describe(view)} is in no activity's window, so a tap on it cannot be followed")
        val window = activity.window
        return window.callback as? TouchCount ?: TouchCount(window.callback).also { window.callback = it }
    }

    /**
     * Taps [point] through the system's input path, as a finger on the touch screen does (the
     * window enters touch mode first, as with a player's touch): a tap handed straight to the view
     * tree was sometimes lost after controller input. Not on the main thread, which receives it.
     */
    internal fun tap(point: TapPoint) {
        check(Looper.myLooper() != Looper.getMainLooper()) { "A tap from the main thread would wait on itself" }
        // input -d (a display) is Android 10+; before it, input reaches display 0 only.
        val command = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) "input -d ${point.display} tap ${point.x} ${point.y}"
        else {
            check(point.display == 0) { "Android ${Build.VERSION.SDK_INT} cannot tap display ${point.display}" }
            "input tap ${point.x} ${point.y}"
        }
        // A tap prints nothing; anything printed is input's error or usage, and the tap was lost.
        val printed = shell(command).trim()
        check(printed.isEmpty()) { "$command failed: $printed" }
        waitUntil("the tap to reach its window") { point.touches.ends > point.before }
    }

    /** What a shell command (as the shell user) prints. Not on the main thread. */
    private fun shell(command: String): String {
        val output = instrumentation.uiAutomation.executeShellCommand(command)
        return android.os.ParcelFileDescriptor.AutoCloseInputStream(output).use { it.readBytes() }.decodeToString()
    }

    /** Waits until no page is sliding in or out: one opening starts off screen, not yet shown. */
    fun awaitPagesSettled() = waitUntil("the pages to settle") { !find(By.id("pages").withKey("moving")).exists() }

    /** Whether the on-screen keyboard is open, on any screen. */
    fun keyboardShown(): Boolean = shell("dumpsys input_method").contains("mInputShown=true")

    /**
     * Closes the on-screen keyboard with Back, as a player does before touching what it covers. In
     * landscape it can cover the whole screen (Android's full-screen editor, as on the emulator's
     * Android 8 Gboard), so a tap meant for the app would type into it instead.
     */
    fun closeKeyboard() {
        if (!keyboardShown()) return
        log.step("keyboard", "close the on-screen keyboard")
        press(KeyEvent.KEYCODE_BACK, fromKeyboard = true)
        waitUntil("the on-screen keyboard to close") { !keyboardShown() }
    }

    // Keys ------------------------------------------------------------------------------------

    /** The device's own controller, so key events come from a real gamepad; null on a phone. */
    private val gamepad: InputDevice? by lazy {
        InputDevice.getDeviceIds().toList().mapNotNull(InputDevice::getDevice)
            .firstOrNull { !it.isVirtual && it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD }
    }

    /**
     * Presses and releases [keyCode] through the system's input path, to whichever window has
     * focus, as the device's controller (or keyboard, for [fromKeyboard]) would.
     */
    fun press(keyCode: Int, holdMillis: Long = 80, fromKeyboard: Boolean = false) {
        // The display whose window takes the key: the one with input focus.
        val focus = onMain { WindowRoots.attached().filter { it.hasWindowFocus() }.map { it.display?.displayId } }
        log.step("key", KeyEvent.keyCodeToString(keyCode), mapOf("holdMillis" to holdMillis, "focus" to focus.joinToString()))
        val source = if (fromKeyboard) InputDevice.SOURCE_KEYBOARD else InputDevice.SOURCE_GAMEPAD
        val device = if (fromKeyboard) KeyEvent.KEYCODE_UNKNOWN else gamepad?.id ?: KeyEvent.KEYCODE_UNKNOWN
        val down = SystemClock.uptimeMillis()
        inject(KeyEvent(down, down, KeyEvent.ACTION_DOWN, keyCode, 0, 0, device, 0, 0, source))
        if (holdMillis > 0) Thread.sleep(holdMillis)
        inject(KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0, 0, device, 0, 0, source))
        idle()
    }

    private fun inject(event: KeyEvent) {
        check(instrumentation.uiAutomation.injectInputEvent(event, true)) { "The system refused $event" }
    }

    /** Types [text] into the focused field through the system's input path. */
    fun type(text: String) {
        log.step("type", text)
        instrumentation.sendStringSync(text)
        idle()
    }

    // The app ---------------------------------------------------------------------------------

    /** The app's activity in front, on whichever screen. */
    fun activity(): KairoActivity<*> = onMain(::activityNow)

    private fun activityNow(): KairoActivity<*> {
        val resumed = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
        return resumed.filterIsInstance<KairoActivity<*>>().firstOrNull()
            ?: ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.PAUSED)
                .filterIsInstance<KairoActivity<*>>().firstOrNull()
            ?: error("No Kairo activity is open (resumed: ${resumed.map(Activity::getLocalClassName)})")
    }

    /** Whether the app's window in front keeps the screen on (FLAG_KEEP_SCREEN_ON, Kairo#90). */
    fun keepsScreenOn(): Boolean = onMain {
        activityNow().window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON != 0
    }

    /** Whether any activity of the app is still open. Main thread only. */
    internal fun anyActivityOpen(): Boolean {
        val registry = ActivityLifecycleMonitorRegistry.getInstance()
        return listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED, Stage.STARTED, Stage.CREATED)
            .any { registry.getActivitiesInStage(it).isNotEmpty() }
    }

    /** [probe] without logging, for polling. */
    fun probeNow(): GameProbe = onMain { activityNow().gameProbe() }

    /** What the running game is doing (KairoActivity.gameProbe). */
    fun probe(): GameProbe = probeNow().also { log.step("probe", it.toString()) }

    /** Waits until the game's session reaches [state], such as "Running". */
    fun waitForGame(state: String = "Running") = waitUntil("the game to be $state") {
        val probe = probeNow()
        check(probe.state != "Error" && probe.state != "Failed") { "The game failed: $probe" }
        probe.state == state
    }

    /** Waits until the running game has drawn [frames] more frames, so time has passed in it. */
    fun waitFrames(frames: Long) {
        val start = probe().details.getValue("frames").toLong()
        waitUntil("$frames more frames") { probeNow().details["frames"]?.toLongOrNull()?.let { it >= start + frames } == true }
    }

    // Guest input --------------------------------------------------------------------------------

    /** The newest guest input so far, to read what arrives after it (GuestInputRecord). */
    fun inputMark(): Long = onMain { activityNow().guestInput.latest }

    /** Every input the guest received after [mark], logged. */
    fun inputSince(mark: Long): List<com.mrjackspade.kairo.frontend.GuestInputRecord.Event> =
        onMain { activityNow().guestInput.since(mark) }.also { events ->
            log.step("input", "${events.size} events since #$mark", mapOf("events" to events.take(40).joinToString()))
        }

    /**
     * How long the guest's first input after [mark] that matches [which] took from the latest
     * touch going down on any of the app's screens, measured in the app (not counting how the test taps).
     */
    fun inputDelayAfterTouch(mark: Long, which: (com.mrjackspade.kairo.frontend.GuestInputRecord.Event) -> Boolean): Long =
        onMain {
            val event = checkNotNull(activityNow().guestInput.since(mark).firstOrNull(which)) { "No matching input since #$mark" }
            event.at - com.mrjackspade.kairo.frontend.TouchClock.lastDown
        }

    /** Waits until the input the guest received after [mark] satisfies [holds]. */
    fun waitForInput(what: String, mark: Long, holds: (List<com.mrjackspade.kairo.frontend.GuestInputRecord.Event>) -> Boolean) =
        waitUntil("the guest to receive $what") { holds(onMain { activityNow().guestInput.since(mark) }) }

    // Launches from outside --------------------------------------------------------------------

    /**
     * Starts [game] the way a frontend does: a VIEW intent for the file's document, sent to the
     * app's launcher activity. Returns once the activity has handled it.
     */
    fun launchExternally(game: android.net.Uri) {
        val target = instrumentation.targetContext
        val launcher = checkNotNull(target.packageManager.getLaunchIntentForPackage(target.packageName)).component
        val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).setComponent(launcher).setData(game)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        log.step("launch", "external VIEW of $game")
        target.startActivity(intent)
        idle()
    }

    val pictures = Pictures(this)
}
