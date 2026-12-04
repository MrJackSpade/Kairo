package com.mrjackspade.kairo.frontend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The program's name an installer gives: its AppName, else its default install folder's last folder. */
class InnoSetupTitleTest {
    @Test fun theAppNameIsTheTitle() {
        assertEquals("Wing Commander Armada", InnoSetupInstaller.title("Wing Commander Armada", "{sd}\\GOG Games\\WC Armada"))
    }

    @Test fun aBraceWrittenDoubledIsOne() {
        assertEquals("Game {Deluxe}", InnoSetupInstaller.title("Game {{Deluxe}", ""))
    }

    @Test fun anAppNameKnownOnlyAsSetupRunsGivesTheInstallFolder() {
        assertEquals("Darklands", InnoSetupInstaller.title("{cm:AppName}", "{sd}\\GOG Games\\Darklands\\"))
        assertEquals("Darklands", InnoSetupInstaller.title("  ", "{pf}/GOG.com/Darklands"))
    }

    @Test fun neitherGivesNone() {
        assertNull(InnoSetupInstaller.title("", "{code:InstallFolder}"))
        assertNull(InnoSetupInstaller.title("{cm:AppName}", ""))
    }
}
