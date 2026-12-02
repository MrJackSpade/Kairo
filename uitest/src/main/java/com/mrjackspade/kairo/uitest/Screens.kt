package com.mrjackspade.kairo.uitest

import com.mrjackspade.kairo.frontend.TestAttributes
import android.view.KeyEvent

/**
 * The app's screens as page objects: each method is something a player does or sees. They use
 * only selectors, touches and controller input (Driver), never the app's internals.
 */
class Screens(val driver: Driver, val app: AppUnderTest, val documents: TestDocuments) {
    val library = Library(driver, app)

    /** The setup page on top, by its title, such as "Choose a games folder". */
    fun setupPage(title: String) = driver.page(title)

    /**
     * Goes through first run as a player would: the controller layout when asked, the games
     * folder ([games], a folder of the test resources), then the BIOS step when the app has one,
     * filled from the test resources' BIOS folder (AppUnderTest.biosResource) by its folder import
     * when [importBios] is set and the tests have one.
     * [onPage] runs with each setup page's title once it is on screen, for tests that check them.
     */
    fun completeFirstRun(games: String = "games", importBios: Boolean = true, onPage: (String) -> Unit = {}): Library {
        val folder = reachFolderStep(onPage)
        onPage(app.folderStepTitle)
        documents.answerFolder(documents.folder(games)) { folder.find(By.id("footer:choose")).tap() }
        app.biosTitle?.let { title ->
            val step = setupPage(title).waitUntilShown()
            onPage(title)
            app.biosResource?.takeIf { importBios }?.let { bios -> importBiosFolder(step, bios) }
            step.find(By.id("footer:done")).tap()
        }
        return library.waitUntilShown()
    }

    /**
     * The games folder step of first run, on screen. A device with a controller is asked for its
     * layout first; that step is answered as completeFirstRun answers it, with [onPage] run on it.
     */
    fun reachFolderStep(onPage: (String) -> Unit = {}): Element {
        val folder = setupPage(app.folderStepTitle)
        driver.waitUntil("a setup page") { controllerLayout.exists() || folder.exists() }
        if (controllerLayout.exists()) answerControllerLayout(onPage)
        return folder.waitUntilShown()
    }

    /** The controller layout page, which a device with a controller shows before anything else. */
    val controllerLayout: Element get() = driver.page("Controller layout")

    /** Answers the controller layout page as a player would: the automatic layout where offered. */
    fun answerControllerLayout(onPage: (String) -> Unit = {}) {
        val layout = controllerLayout.waitUntilShown()
        onPage("Controller layout")
        val auto = layout.find(By.id("layout:AUTO"))
        (if (auto.exists()) auto else layout.find(By.id("layout:WITH_STICKS"))).tap()
        layout.find(By.id("footer:continue")).tap()
    }

    /** A BIOS file's row on a BIOS page, by its file name (row id "firmware<set>-<file>"). */
    fun biosRow(page: Element, file: String) =
        page.find(By.idMatching(Regex("firmware\\d+-" + Regex.escape(file))))

    /**
     * Imports the test resources' [bios] folder from a BIOS page's folder row, and waits until the
     * import has finished: a BIOS file is installed (or every set shows the test BIOS's files in
     * it), every required one is, and the folder row no longer shows it working. Until then the
     * page refuses to move on, which an app whose BIOS files are all optional would otherwise not
     * wait for.
     */
    fun importBiosFolder(page: Element, bios: String = checkNotNull(app.biosResource) { "${app.name}'s tests have no BIOS files" }) {
        val folderRow = page.find(By.id("firmware-folder"))
        documents.answerFolder(documents.folder(bios)) { folderRow.tap() }
        fun installed(file: AppUnderTest.BiosFile) = biosRow(page, file.file).find(By.id("value")).textNow() == "Installed"
        fun installed(set: AppUnderTest.BiosSet) =
            page.find(By.id("firmware${set.index}-files")).find(By.id("value")).textNow()?.startsWith("${set.installed} of ") == true
        driver.waitUntil("the BIOS import from $bios to finish") {
            val some = app.biosFiles.any(::installed) || (app.biosSets.isNotEmpty() && app.biosSets.all(::installed))
            some && app.biosFiles.filter { it.required }.all(::installed) && !folderRow.find(By.id("busy")).exists()
        }
    }

    /** The Machine page, from the library menu: machine defaults and the BIOS rows. */
    fun openMachinePage(): Element {
        library.openMenu().find(By.id("f-machine")).tap()
        return driver.page("Machine").waitUntilShown()
    }

    /** Opens the in-game menu, as the controller's menu button does. */
    fun openGameMenu(): Element {
        driver.press(KeyEvent.KEYCODE_BUTTON_MODE)
        return driver.page("flyout").waitUntilShown()
    }

    /**
     * Saves the running game to [slot] from the game [menu] (open, the game paused), replacing a
     * save there as the player confirms, and waits for the app to say it saved; then closes the
     * menu and waits for the game to run again.
     */
    fun saveState(slot: Int, menu: Element = openGameMenu().also { driver.waitForGame("Paused") }) {
        menu.find(By.item("f-save")).tap()
        val card = driver.page("Save state").waitUntilShown().find(By.item("slot$slot"))
        card.tap()
        driver.find(By.id("confirm.go")).takeIf { it.exists() }?.tap()
        awaitSlotMessage("Saved to slot $slot", "Save failed")
        closeMenu()
        driver.waitForGame("Running")
    }

    /**
     * Loads [slot] from the game menu, confirming as the player does, and waits for the app to say
     * it loaded. The app then closes the menu and the game runs on from the loaded state at once.
     */
    fun loadState(slot: Int) {
        openGameMenu().find(By.item("f-load")).tap()
        driver.page("Load state").waitUntilShown().find(By.item("slot$slot")).tap()
        driver.find(By.id("confirm.go")).tap()
        awaitSlotMessage("Loaded slot $slot", "Load failed")
    }

    /** Waits for the app's message [done]; fails at once with its message when it starts [failed]. */
    private fun awaitSlotMessage(done: String, failed: String) = driver.waitUntil("the app to say \"$done\"") {
        val texts = driver.visibleTexts()
        texts.firstOrNull { it.startsWith(failed) }?.let { throw AssertionError(it) }
        done in texts
    }

    /** Closes the menu and any page over the game, as the menu button does, when one is open. */
    fun closeMenu() {
        driver.idle()
        val pages = driver.find(By.id("page"))
        if (pages.exists()) {
            driver.press(KeyEvent.KEYCODE_BUTTON_MODE)
            pages.waitUntilGone()
        }
    }

    /**
     * Opens the choice row [row] on [page] and picks [option], or else the first option not chosen
     * now; returns the option's id once the choice page has closed.
     */
    fun choose(page: Element, row: String, option: String? = null): String {
        val title = page.find(By.item(row)).find(By.id("label")).text()
        page.find(By.item(row)).tap()
        val choices = driver.page(title).waitUntilShown()
        // Without a named option: the first one not chosen now whose value differs from what Default
        // gives ("All games: 512 KB"), so the pick changes what the game gets.
        val defaultRow = choices.find(By.item("o:default"))
        val defaultValue = if (defaultRow.exists()) defaultRow.find(By.id("description")).textNow()?.substringAfter(": ") else null
        // A long list is recycled: the named option may be scrolled out of it.
        val picked = option?.let { choices.find(By.item("o:$it")).revealIn(choices.choiceRows()) }
            ?: choices.find(By.anyItem()).all().first {
                it.key() == "false" && it.itemId().startsWith("o:") && it.itemId() != "o:default" &&
                    it.find(By.id("label")).textNow() != defaultValue
            }
        val id = picked.itemId().removePrefix("o:")
        picked.tap()
        choices.waitUntilGone()
        driver.log.step("choose", "$row = $id")
        return id
    }

    /**
     * Maps [control] ("a", "b", "start", …) to the first key of the guest's keyboard on the Button
     * mapping page [mapping], saves, and returns the key's guest code.
     */
    fun mapToFirstKey(mapping: Element, control: String): Int {
        mapping.find(By.item("m:$control")).tap()
        val target = driver.page("Button target").waitUntilShown()
        target.find(By.item("tab:KEYS")).tap()
        val key = target.find(By.id("target.key")).nth(0)
        val code = checkNotNull(key.key()?.toInt()) { "The key picker's first key has no code" }
        key.tap()
        target.find(By.id("footer:save")).tap()
        target.waitUntilGone()
        driver.log.step("map", "$control = key $code")
        return code
    }

    /** The running game's settings, from its menu. */
    fun openGameSettingsInGame(): Element {
        openGameMenu().find(By.item("f-game")).tap()
        return driver.page("Game settings").waitUntilShown()
    }

    /**
     * Confirms what the last tap asked about, by its button that is not Cancel: a modal's (titled
     * confirmations) or the tray's under the row (the others).
     */
    fun confirm() {
        val modal = driver.find(By.id("modal.button"))
        val tray = driver.find(By.id("tray.button"))
        driver.waitUntil("a confirmation") { modal.exists() || tray.exists() }
        val buttons = if (modal.exists()) modal.all() else tray.all()
        buttons.first { it.key() != "Cancel" }.tap()
    }

    /** Ends the running game and returns to the library: the menu's Return to library, confirmed. */
    fun endGame(): Library {
        openGameMenu().find(By.item("f-library")).tap()
        confirm()
        return library.waitUntilShown()
    }

    /** Closes the app through the menu's Exit, confirmed, and waits until no activity of it is open. */
    fun exitApp(menu: Element) {
        menu.find(By.item("f-exit")).tap()
        confirm()
        driver.waitUntil("the app to close") { !driver.onMain { driver.anyActivityOpen() } }
    }
}

/** The library: the header, search, the game list, and its menu. */
class Library(private val driver: Driver, private val app: AppUnderTest) {
    val brand = driver.find(By.id("library.brand"))
    val list = driver.find(By.id("library.list"))
    private val scanning = driver.find(By.id("library.scanning"))

    fun waitUntilShown(): Library {
        brand.waitUntilShown()
        return this
    }

    /** Waits until no scan runs and [title] is listed, so the list is complete and the catalog read. */
    fun waitForGame(title: String): Library {
        driver.waitUntil("the library to list \"$title\"") { !scanning.exists() && reveal(title) }
        return this
    }

    /** The entry for [title], brought into view. */
    fun entry(title: String): Element {
        waitForGame(title)
        return driver.find(By.id("library.entry").withText(title))
    }

    /** Every entry, top to bottom, as (key, title, file line); scrolls through the whole list. */
    fun entries(): List<Entry> {
        val seen = LinkedHashMap<String, Entry>()
        driver.onMain { driver.resolve(listOf(By.id("library.list"))).lastOrNull()?.let { (it as android.widget.AbsListView).setSelection(0) } }
        driver.idle()
        while (true) {
            driver.find(By.id("library.entry")).all().forEach { row ->
                val key = row.keyNow() ?: return@forEach
                seen.getOrPut(key) { Entry(key, row.find(By.id("title")).text(), row.find(By.id("detail")).text()) }
            }
            val moved = scrollDown()
            driver.idle()
            if (!moved) break
        }
        driver.log.step("entries", "${seen.size} entries", mapOf("titles" to seen.values.joinToString(" | ") { it.title }))
        return seen.values.toList()
    }

    /** Scrolls the list to its end, as a finger leaves it; returns the first row it then shows. */
    fun scrollToEnd(): Int {
        driver.log.step("scroll", "id=library.list to its end")
        while (scrollDown()) driver.idle()
        driver.awaitUiFrames()
        return firstShownRow()
    }

    /** The position of the first row the list shows. */
    fun firstShownRow(): Int = driver.onMain { listView().firstVisiblePosition }

    /** How many entry lists the library has published (the list's test key), for [awaitPublishAfter]. */
    fun publishedLists(): Int = driver.onMain { checkNotNull(TestAttributes.key(listView())) { "The list has no test key" }.toInt() }

    /** Waits until the library published an entry list after the [before]-th and no scan runs. */
    fun awaitPublishAfter(before: Int) {
        driver.waitUntil("the library to publish its games again") { publishedLists() > before && !scanning.exists() }
    }

    /** Scrolls the list a screen down; false when it was at its end. */
    private fun scrollDown(): Boolean = driver.onMain {
        val view = listView()
        view.canScrollList(1).also { if (it) view.scrollListBy(view.height * 4 / 5) }
    }

    private fun listView() = driver.resolve(listOf(By.id("library.list"))).last() as android.widget.AbsListView

    class Entry(val key: String, val title: String, val file: String) {
        /** Whether this entry is listed from [file], a path below the games folder (By.fromFile). */
        fun isFrom(file: String) = key == file || key.startsWith("$file/")
    }

    /**
     * The entry listed from [file], a path below the games folder, brought into view: the way to
     * name one game where several entries share its title.
     */
    fun entryFrom(file: String): Element {
        val entry = driver.find(By.id("library.entry") and By.fromFile(file))
        driver.waitUntil("the library to list $file") { !scanning.exists() && reveal(entry) }
        return entry
    }

    private fun reveal(title: String): Boolean = reveal(driver.find(By.id("library.entry").withText(title)))

    private fun reveal(entry: Element): Boolean {
        if (entry.exists()) return true
        return try { entry.revealIn(list); true } catch (_: AssertionError) { false }
    }

    /** Opens [title]'s game page. */
    fun open(title: String): GamePage = open(entry(title), title)

    /** Opens the game page of [entry], such as [entryFrom]'s. */
    fun open(entry: Element, game: String? = null): GamePage {
        entry.tap()
        return GamePage(driver, app, game).also { it.page.waitUntilShown() }
    }

    fun openMenu(): Element {
        driver.find(By.id("library.menu")).tap()
        return driver.page("flyout").waitUntilShown()
    }

    /** Opens search and types [term] in whichever field takes it (the lower screen's on a dual-screen device). */
    fun search(term: String) {
        driver.find(By.id("library.search")).tap()
        val lower = driver.find(By.id("secondary.search.field"))
        val field = if (lower.exists()) lower else driver.find(By.id("library.search.field"))
        field.waitUntilShown()
        driver.type(term)
    }
}

/** A game's page: its picture and description, Play, and Game settings. */
class GamePage(private val driver: Driver, private val app: AppUnderTest, private val game: String?) {
    // The game screen's: a two-screen device's lower screen opens the game's page a moment before it.
    val page = driver.find(By.mainPage("Game"))

    /** Starts the game and waits until it runs, answering the notice its start shows as a player does. */
    fun play() {
        page.find(By.id("play")).tap()
        driver.waitForGame("Running")
        answerLaunchNotice(driver, app, checkNotNull(game) { "Open the game by its title to play it" })
    }

    /**
     * The game's settings: from the page's Game settings, or, on a two-screen device, where the
     * lower screen already shows them once the game is open (Kairo#43).
     */
    fun openSettings(): Element {
        val settings = driver.page("Game settings")
        // A two-screen device's lower screen shows them a moment after the game opens, and hides the
        // page's button then: its button may be on screen for that moment, so never race it.
        if (!twoScreens) page.find(By.id("settings")).tap()
        return settings.waitUntilShown()
    }

    /**
     * The game's settings on the game screen itself, as the controller's Menu opens them from the
     * game's page: on a two-screen device too, where its Game settings button is on the lower screen.
     */
    fun openSettingsAbove(): Element {
        if (!twoScreens) return openSettings()
        // The page takes the controller once it has slid in, as a player sees it there.
        driver.awaitPagesSettled()
        driver.press(android.view.KeyEvent.KEYCODE_BUTTON_MODE)
        return driver.find(By.mainPage("Game settings")).waitUntilShown()
    }

    /**
     * Whether the app shows its lower screen, where a game's settings go beside its page: known at
     * once, unlike [settingsBeside], which is false until they arrive there.
     */
    private val twoScreens: Boolean get() = driver.find(By.id("secondary.library")).exists()

    /** Whether the game's settings are on a two-screen device's lower screen, beside its page. */
    val settingsBeside: Boolean get() = driver.find(By.id("secondary.library")).find(By.page("Game settings")).exists()

    /**
     * Back from the game's settings to its page: Back on one screen. On two screens the settings
     * stay on the lower screen while the page is open above (Kairo#43), so there is nothing to leave.
     */
    fun closeSettings() {
        if (settingsBeside) return
        driver.press(android.view.KeyEvent.KEYCODE_BUTTON_B)
        page.find(By.id("play")).waitUntilShown()
    }
}

/** Answers the notice starting [game] shows ([AppUnderTest.launchNotice]) as a player does; nothing when it shows none. */
fun answerLaunchNotice(driver: Driver, app: AppUnderTest, game: String, inLibrary: Boolean = true) {
    val (title, answer) = app.launchNotice(game, inLibrary) ?: return
    val notice = driver.find(By.id("notice"))
    notice.find(By.id("notice.title").withText(title)).waitUntilShown()
    notice.find(By.id("notice.button").withText(answer)).tap()
    driver.waitUntil("the notice to close") { !notice.exists() }
}
