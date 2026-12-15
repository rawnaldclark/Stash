package com.stash.app

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The listener's own Tidal token (`tidal_account`, sealed with this phone's keys) is a login like the Qobuz one: it is in
 * neither a cloud backup nor a phone-to-phone transfer. Reads the rules file itself, as Android does.
 */
class TidalAccountStaysOnThisPhoneTest {

    private val rules = File("src/main/res/xml/data_extraction_rules.xml").readText()

    private fun section(name: String): String = rules.substringAfter("<$name>").substringBefore("</$name>")

    @Test fun `the Tidal account store is in neither a cloud backup nor a phone-to-phone transfer`() {
        for (part in listOf("cloud-backup", "device-transfer")) {
            val line = """<exclude domain="file" path="datastore/tidal_account.preferences_pb" />"""
            assertTrue("tidal_account is left out of $part", line in section(part))
        }
    }
}
