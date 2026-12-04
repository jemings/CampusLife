package campuslife.android

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.w3c.dom.Element
import org.xmlpull.v1.XmlPullParser

/**
 * Decision 12: the app's data is in no cloud backup and goes in no device transfer, recordings (filesDir/recordings)
 * and Blob copies included; the token's Keystore key stays on this device, so the vault would not open elsewhere.
 */
@RunWith(AndroidJUnit4::class)
class AtRestTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `the app does not allow backup`() {
        assertEquals(0, context.applicationInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test
    fun `the data extraction rules keep every domain out of cloud backups and device transfers`() {
        val rules = context.resources.getIdentifier("data_extraction_rules", "xml", context.packageName)
        assertNotEquals("no data extraction rules", 0, rules)
        assertEquals("@xml/data_extraction_rules", applicationAttribute("dataExtractionRules"))

        val excluded = mutableMapOf<String, MutableSet<String>>()
        val included = mutableListOf<String>()
        var section: String? = null
        context.resources.getXml(rules).use { xml ->
            while (xml.next() != XmlPullParser.END_DOCUMENT) {
                if (xml.eventType != XmlPullParser.START_TAG) continue
                when (xml.name) {
                    "cloud-backup", "device-transfer" -> section = xml.name
                    "exclude" -> {
                        assertEquals("the whole domain", ".", xml.getAttributeValue(null, "path"))
                        excluded.getOrPut(section!!) { mutableSetOf() } += xml.getAttributeValue(null, "domain")
                    }
                    "include" -> included += xml.getAttributeValue(null, "domain")
                }
            }
        }

        assertEquals(emptyList<String>(), included)
        // filesDir, where recordings/ and blobs/ are, is the file domain.
        assertEquals(mapOf("cloud-backup" to DOMAINS, "device-transfer" to DOMAINS), excluded)
    }

    /** An attribute of <application> in the app's manifest, which Robolectric's ApplicationInfo does not carry for this one. */
    private fun applicationAttribute(name: String): String? {
        val manifest = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder()
            .parse(File("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element
        return application.getAttributeNS(ANDROID, name).ifEmpty { null }
    }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
        val DOMAINS = setOf(
            "root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref",
        )
    }
}
