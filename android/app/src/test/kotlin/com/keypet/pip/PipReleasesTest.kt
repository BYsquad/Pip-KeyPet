package com.keypet.pip

import com.keypet.pip.PipReleases.Asset
import org.junit.Assert.*
import org.junit.Test

class PipReleasesTest {
    private fun firmware(tag: String) = Asset(tag, "keypet-c.bin", 2048, null)
    private val app = Asset("v1.1.3-rc.10", "Pip-Android-1.1-rc.10.apk", 4096, null)
    private val releases = listOf(firmware("v1.1.3-rc.9"), app, firmware("v1.1.3-rc.10"),
        firmware("v1.1.3-rc.2"), firmware("v1.1.3-beta"))

    @Test fun appUsesFilenameAndNumericCandidateOrder() {
        assertEquals(app, PipReleases.select(releases, "1.1-rc.9", true))
        assertNull(PipReleases.select(releases, "1.1-rc.10", true))
        assertNull(PipReleases.select(releases, "1.1.0", true))
    }

    @Test fun rollbackSkipsCurrentAndNewerVersions() {
        assertEquals("1.1.3-rc.9", PipReleases.select(releases, "v1.1.3-rc.10", false, true)?.version)
        assertEquals("1.1.3-rc.2", PipReleases.select(releases, "1.1.3-rc.9", false, true)?.version)
        assertNull(PipReleases.select(releases, "1.1.3-rc.2", false, true))
        assertNull(PipReleases.select(releases, "", false))
    }

    @Test fun stableFollowsReleaseCandidates() {
        val stable = firmware("v1.1.3")
        assertEquals(stable, PipReleases.select(releases + stable, "1.1.3-rc.10", false))
        assertNull(PipReleases.select(releases, "1.1.3", false))
    }
}
