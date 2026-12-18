package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.4: in-app updater decisions (POS-style, manual check only). */
class UpdaterTest {

    private val goodJson =
        """{"version":"0.4.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.4.0/nyi-launcher.apk"}"""

    @Test
    fun `version json from CI parses`() {
        val info = Updater.parseVersionJson(goodJson)!!
        assertEquals("0.4.0", info.version)
        assertTrue(info.apkUrl.endsWith("nyi-launcher.apk"))
    }

    @Test
    fun `v prefix is accepted and stripped`() {
        val info = Updater.parseVersionJson(
            """{"version":"v0.5.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk"}"""
        )!!
        assertEquals("0.5.0", info.version)
    }

    @Test
    fun `malformed payloads never become phantom updates`() {
        assertNull(Updater.parseVersionJson("not json"))
        assertNull(Updater.parseVersionJson("{}"))
        assertNull(
            Updater.parseVersionJson(
                """{"version":"0.4.0"}"""
            )
        )
        assertNull(
            Updater.parseVersionJson(
                """{"version":"soon","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk"}"""
            )
        )
        // Only our GitHub releases over HTTPS may reach the installer.
        assertNull(
            Updater.parseVersionJson(
                """{"version":"9.9.9","apkUrl":"http://github.com/x/y.apk"}"""
            )
        )
        assertNull(
            Updater.parseVersionJson(
                """{"version":"9.9.9","apkUrl":"https://evil.example/y.apk"}"""
            )
        )
        // v0.8.1: pinned to our repo — another GitHub account's
        // release must never reach the installer.
        assertNull(
            Updater.parseVersionJson(
                """{"version":"9.9.9","apkUrl":"https://github.com/someone-else/nyi-launcher/releases/download/v9.9.9/nyi-launcher.apk"}"""
            )
        )
        assertNull(
            Updater.parseVersionJson(
                """{"version":"9.9.9","apkUrl":"https://github.com/Naythuya22/other-repo/releases/download/v9.9.9/x.apk"}"""
            )
        )
    }

    @Test
    fun `version comparison orders dotted numbers`() {
        assertTrue(Updater.compareVersions("0.4.0", "0.3.0") > 0)
        assertTrue(Updater.compareVersions("0.3.0", "0.4.0") < 0)
        assertEquals(0, Updater.compareVersions("0.4.0", "0.4.0"))
        assertEquals(0, Updater.compareVersions("0.4", "0.4.0"))
        assertTrue(Updater.compareVersions("1.0.0", "0.9.9") > 0)
        assertTrue(Updater.compareVersions("0.10.0", "0.9.0") > 0)
        // Unparseable compares equal: never offer what we cannot reason about.
        assertEquals(0, Updater.compareVersions("soon", "0.3.0"))
    }

    @Test
    fun `update offered only when strictly newer`() {
        val latest = UpdateInfo("0.4.0", "https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk")
        assertTrue(Updater.isUpdateAvailable("0.3.0", latest))
        assertFalse(Updater.isUpdateAvailable("0.4.0", latest))
        assertFalse(Updater.isUpdateAvailable("0.5.0", latest))
    }

    @Test
    fun `download percent is clamped and honest about unknown size`() {
        assertEquals(0, Updater.downloadPercent(0, 1000))
        assertEquals(50, Updater.downloadPercent(500, 1000))
        assertEquals(100, Updater.downloadPercent(1000, 1000))
        assertEquals(100, Updater.downloadPercent(1500, 1000))
        assertNull(Updater.downloadPercent(500, 0))
        assertNull(Updater.downloadPercent(500, -1))
    }

    @Test
    fun `apk file name carries the version`() {
        assertEquals("nyi-launcher-0.4.0.apk", Updater.apkFileName("0.4.0"))
    }

    // ---- v0.5: release notes for the web UI menu ----

    @Test
    fun `notes are parsed when present`() {
        val info = Updater.parseVersionJson(
            """{"version":"0.5.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk",""" +
                """"notes":"Update ကို ☰ menu ထဲ ရွှေ့လိုက်ပါပြီ။\n⬆ ခလုတ် မရှိတော့ပါ။"}"""
        )!!
        assertEquals(
            "Update ကို ☰ menu ထဲ ရွှေ့လိုက်ပါပြီ။\n⬆ ခလုတ် မရှိတော့ပါ။",
            info.notes
        )
    }

    @Test
    fun `absent notes read as empty, not a failed check`() {
        // Older CI payloads have no notes field at all.
        val info = Updater.parseVersionJson(goodJson)!!
        assertEquals("", info.notes)
    }

    @Test
    fun `non-string notes read as empty, never a phantom failure`() {
        for (notesJson in listOf("42", "null", "true", """{"x":1}""", """["a"]""")) {
            val info = Updater.parseVersionJson(
                """{"version":"0.5.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk","notes":$notesJson}"""
            )!!
            assertEquals("notes=$notesJson", "", info.notes)
        }
    }

    @Test
    fun `oversized notes are truncated to the cap`() {
        val longNotes = "a".repeat(Updater.MAX_NOTES_LENGTH + 500)
        val info = Updater.parseVersionJson(
            """{"version":"0.5.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk","notes":"$longNotes"}"""
        )!!
        assertEquals(Updater.MAX_NOTES_LENGTH, info.notes.length)

        val exactNotes = "b".repeat(Updater.MAX_NOTES_LENGTH)
        val exact = Updater.parseVersionJson(
            """{"version":"0.5.0","apkUrl":"https://github.com/Naythuya22/nyi-launcher/releases/download/v0.5.0/nyi-launcher.apk","notes":"$exactNotes"}"""
        )!!
        assertEquals(exactNotes, exact.notes)
    }
}
