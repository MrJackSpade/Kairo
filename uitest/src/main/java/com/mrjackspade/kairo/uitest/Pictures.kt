package com.mrjackspade.kairo.uitest

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.HandlerThread
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.View
import android.view.Window
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import java.util.concurrent.CountDownLatch
import kotlin.math.abs

/** A picture the app showed, and what the tests ask of it. */
class Picture(val bitmap: Bitmap) {
    /** The share of sampled pixels that are not nearly black: 0 for a blank screen. */
    fun litFraction(): Double = sample().count { (Color.red(it) + Color.green(it) + Color.blue(it)) > 48 }.toDouble() / samples

    /**
     * Whether the game drew something: more lit than a line of text, about 0.005 of the screen. A
     * cursor alone is far less; a game's own text prompt, such as Digger's, is more.
     */
    fun drawn(): Boolean = litFraction() > DRAWN

    /** How many colours the sampled pixels use: 1 for a blank screen, more for a picture. */
    fun distinctColors(): Int = sample().toSet().size

    /**
     * The share of the picture's cells (a [GRID] by [GRID] split) whose average colour differs clearly
     * from [other]'s: 0 for the same picture. Cells, not single pixels: a point every few pixels
     * lands on one colour of a dither, so a dithered picture and a plain one in that colour looked
     * the same (Thunder Force's terrain and its blank blue playfield, Kairo88's slot test).
     */
    fun difference(other: Picture): Double {
        require(bitmap.width == other.bitmap.width && bitmap.height == other.bitmap.height) {
            "Pictures of different sizes: ${bitmap.width}x${bitmap.height} and ${other.bitmap.width}x${other.bitmap.height}"
        }
        val mine = cells
        val theirs = other.cells
        return (0 until samples).count { cell ->
            val at = cell * 3
            abs(mine[at] - theirs[at]) + abs(mine[at + 1] - theirs[at + 1]) + abs(mine[at + 2] - theirs[at + 2]) > 48
        }.toDouble() / samples
    }

    /** Each cell's average red, green and blue, row by row. */
    private val cells: IntArray by lazy {
        val width = bitmap.width
        val height = bitmap.height
        val sums = LongArray(samples * 3)
        val counts = IntArray(samples)
        val line = IntArray(width)
        for (y in 0 until height) {
            bitmap.getPixels(line, 0, width, 0, y, width, 1)
            val row = y * GRID / height
            for (x in 0 until width) {
                val cell = row * GRID + x * GRID / width
                val pixel = line[x]
                sums[cell * 3] += Color.red(pixel).toLong()
                sums[cell * 3 + 1] += Color.green(pixel).toLong()
                sums[cell * 3 + 2] += Color.blue(pixel).toLong()
                counts[cell]++
            }
        }
        IntArray(samples * 3) { (sums[it] / counts[it / 3]).toInt() }
    }

    private val samples = GRID * GRID
    private fun sample(): List<Int> = (0 until GRID).flatMap { row ->
        (0 until GRID).map { column ->
            bitmap.getPixel((column * 2 + 1) * bitmap.width / (GRID * 2), (row * 2 + 1) * bitmap.height / (GRID * 2))
        }
    }

    private companion object {
        const val GRID = 64
        const val DRAWN = 0.005
    }
}

/** Copies what the app shows: the game's picture, and screenshots of every window. */
class Pictures internal constructor(private val driver: Driver) {
    private val thread = HandlerThread("KairoUiTest-pixels").apply { start() }
    private val handler = Handler(thread.looper)

    /** The game's picture as the player sees it now, from the game surface; saved to the log. */
    fun game(name: String = "game"): Picture = logged(name, captureGame())

    /**
     * The game's picture once it shows one ([Picture.drawn]), as [Patience] allows; saved to the log.
     * A game still booting shows its firmware's few lines of text first, for as long as the machine
     * takes to load it (longer on the emulator than on a device), so a test that needs the game's own
     * picture waits for it rather than for a count of frames.
     */
    fun drawnGame(name: String = "game"): Picture {
        var picture: Picture? = null
        driver.waitUntil("the game to draw a picture") { captureGame().also { picture = it }.drawn() }
        return logged(name, checkNotNull(picture))
    }

    /**
     * Waits, as [Patience] allows, for the game's picture to hold: two pictures [frames] frames apart
     * differing by less than [tolerance] ([Picture.difference]). A state saved on such a picture shows
     * it again a few frames after its load (the game runs on from it at once), where one saved as the
     * whole screen changes may not (KairoMSX#63). A game that animates in place holds within the
     * tolerance its pictures are compared with; asking for the very same picture never ends for it.
     * The picture must be drawn ([Picture.drawn]): a blank screen between scenes holds too, but the
     * scene after it may come a frame after the load (Kairo68's boot game, black before its title).
     * And the core must be done loading ("core.loading"): a machine loading from its disk runs flat
     * out, so a state saved during a load (Gemcell's desktop while it loads, KairoST#97) finishes
     * that load, hundreds of frames, before a picture can be taken after its load.
     */
    fun awaitSteadyGame(frames: Long, tolerance: Double) {
        var last = captureGame()
        driver.waitUntil("the game's drawn picture to hold for $frames frames, with no load running") {
            driver.waitFrames(frames)
            val now = captureGame()
            val loading = driver.probeNow().details["core.loading"] == "1"
            (!loading && now.drawn() && last.drawn() && now.difference(last) < tolerance).also { last = now }
        }
    }

    private fun captureGame(): Picture {
        driver.find(By.id("game.surface")).waitUntilShown()
        // A surface no frame has reached yet has nothing to copy (PixelCopy's ERROR_SOURCE_NO_DATA):
        // a booting game may publish many frames before the first is shown (KairoST#92).
        driver.waitUntil("the game to show its first frame") {
            checkNotNull(driver.probeNow().details["presented"]) { "The probe reports no presented frames" }.toLong() > 0
        }
        val view = driver.onMain { driver.resolve(listOf(By.id("game.surface"))).last() as SurfaceView }
        return Picture(copy(view))
    }

    private fun logged(name: String, picture: Picture): Picture {
        driver.log.image(name, picture.bitmap)
        driver.log.step("picture", "id=game.surface", mapOf("lit" to picture.litFraction(), "colors" to picture.distinctColors()))
        return picture
    }

    /** A screenshot of each of the app's windows (both screens of a dual-screen device), saved to the log. */
    fun screenshot(name: String) {
        val activities = driver.onMain {
            val registry = ActivityLifecycleMonitorRegistry.getInstance()
            (registry.getActivitiesInStage(Stage.RESUMED) + registry.getActivitiesInStage(Stage.PAUSED)).distinct()
        }
        for (activity in activities) {
            val label = "$name-${activity.localClassName.substringAfterLast('.')}-display${driver.onMain { activity.display?.displayId }}"
            driver.log.image(label, window(activity))
        }
    }

    /**
     * An activity's window, with its surfaces (which a window copy leaves blank) drawn in place:
     * under the window, as the screen shows them, so a page over the game covers the picture.
     */
    private fun window(activity: Activity): Bitmap {
        val window: Window = activity.window
        val decor = driver.onMain { window.decorView }
        val (width, height) = driver.onMain { decor.width to decor.height }
        val views = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        PixelCopy.request(window, views, { result = it; latch.countDown() }, handler)
        latch.await()
        check(result == PixelCopy.SUCCESS) { "Copying the window of ${activity.localClassName} failed ($result)" }
        val surfaces = driver.onMain { Views.descendants(decor).filterIsInstance<SurfaceView>().filter(Views::onScreen).toList() }
        val bitmap = Bitmap.createBitmap(views.width, views.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        for (surface in surfaces) {
            val bounds = driver.onMain { Views.boundsInWindow(surface) }
            canvas.drawBitmap(copy(surface), null, bounds, null)
        }
        canvas.drawBitmap(views, 0f, 0f, null)
        return bitmap
    }

    private fun copy(view: SurfaceView): Bitmap {
        val (width, height) = driver.onMain { view.width to view.height }
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val latch = CountDownLatch(1)
        var result = PixelCopy.ERROR_UNKNOWN
        PixelCopy.request(view, bitmap, { result = it; latch.countDown() }, handler)
        latch.await()
        check(result == PixelCopy.SUCCESS) { "Copying ${Views.describe(view as View)} failed ($result)" }
        return bitmap
    }
}
