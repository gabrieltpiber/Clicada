package com.camapp.probe

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

private const val ANDROID = "http://schemas.android.com/apk/res/android"

/**
 * What the app itself asks for and gives away. The test of the same name in androidTest looks at the installed app,
 * with whatever its libraries have added, but takes a phone.
 */
class ManifestPrivacyTest {
    // Gradle runs unit tests in the directory of the module.
    private val manifest = parse("src/main/AndroidManifest.xml")

    @Test fun asksForNothingButTheCamera() {
        // Includes uses-permission-sdk-23, which asks just as well.
        val permissions = manifest.children().filter { it.tagName.startsWith("uses-permission") }
        assertEquals(
            listOf("uses-permission" to "android.permission.CAMERA"),
            permissions.map { it.tagName to it.android("name") },
        )
    }

    @Test fun allowsNoBackup() {
        val application = manifest.children().single { it.tagName == "application" }
        assertEquals("false", application.android("allowBackup"))
        assertEquals("false", application.android("fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", application.android("dataExtractionRules"))
    }

    @Test fun leavesAllStorageOutOfBackupsAndTransfers() {
        val rules = parse("src/main/res/xml/data_extraction_rules.xml")
        assertEquals("data-extraction-rules", rules.tagName)
        // No others: Android takes a cross-platform-transfer as opting in, whatever it leaves out.
        assertEquals(listOf("cloud-backup", "device-transfer"), rules.children().map { it.tagName }.sorted())

        val storage = listOf("root", "file", "database", "sharedpref")
        val domains = storage + storage.map { "device_$it" } + "external"
        for (section in rules.children()) {
            assertEquals(
                "excludes in ${section.tagName}",
                domains.map { "exclude $it ." }.sorted(),
                section.children()
                    .map { "${it.tagName} ${it.getAttribute("domain")} ${it.getAttribute("path")}" }.sorted(),
            )
        }
    }

    private fun parse(path: String): Element =
        DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isXIncludeAware = false
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        }.newDocumentBuilder().parse(File(path)).documentElement

    private fun Element.children(): List<Element> =
        (0 until childNodes.length).map { childNodes.item(it) }.filterIsInstance<Element>()

    private fun Element.android(name: String): String = getAttributeNS(ANDROID, name)
}
