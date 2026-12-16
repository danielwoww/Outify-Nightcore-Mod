package cc.tomko.outify.ui.viewmodel

import cc.tomko.outify.BuildConfig
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckerTest {
    @Test
    fun aHigherModNumberIsAnUpdate() {
        assertTrue(UpdateChecker.isNewer("v2.1.0-nightcore.5", "2.1.0-nightcore.4"))
        assertTrue(UpdateChecker.isNewer("v2.1.0-nightcore.10", "2.1.0-nightcore.9"))
    }

    @Test
    fun theSameOrAnOlderModNumberIsNot() {
        assertFalse(UpdateChecker.isNewer("v2.1.0-nightcore.4", "2.1.0-nightcore.4"))
        assertFalse(UpdateChecker.isNewer("v2.1.0-nightcore.3", "2.1.0-nightcore.4"))
    }

    @Test
    fun theOutifyVersionCountsFirst() {
        assertTrue(UpdateChecker.isNewer("v2.2.0-nightcore.1", "2.1.0-nightcore.4"))
        assertFalse(UpdateChecker.isNewer("v2.1.0-nightcore.9", "2.2.0-nightcore.1"))
    }

    @Test
    fun thisBuildRecognisesTheNextRelease() {
        val (base, mod) = BuildConfig.VERSION_NAME.split("-nightcore.")
        assertTrue(UpdateChecker.isNewer("v$base-nightcore.${mod.toInt() + 1}", BuildConfig.VERSION_NAME))
    }
}
