package campuslife.android

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element

/** What the screens say is true of a phone that holds the data alone (D50): the words of the app, by the name of each. */
class WordsTest {
    private val said: Map<String, String> = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        .parse(File("src/main/res/values/strings.xml")).documentElement.childNodes
        .let { nodes -> (0 until nodes.length).map(nodes::item) }
        .filterIsInstance<Element>()
        .associate { it.getAttribute("name") to it.textContent }

    private fun saying(words: Regex): Set<String> = said.filterValues { words.containsMatchIn(it) }.keys

    @Test
    fun `no screen speaks of a Hub, a computer, a connection or a sending`() {
        val apart = "hub|허브|\\bPC\\b|컴퓨터|노트북|랩톱|서버|페어링|pairing|QR|동기화|업로드|전송|네트워크|인터넷|와이파이|wi-?fi|오프라인|보낼|보냄|도착|아직 오지"

        // Of what a note was made without, where notes are made.
        assertEquals(setOf("lectures_warn_excluded"), saying(Regex(apart, RegexOption.IGNORE_CASE)))
    }

    /** Until there is one (#312), a word of a backup may only say that there is none. */
    @Test
    fun `no screen promises a backup`() {
        assertEquals(setOf("settings_backup", "settings_backup_none"), saying(Regex("백업|backup", RegexOption.IGNORE_CASE)))
        assertEquals("아직 백업하지 않았습니다.", said["settings_backup_none"])
    }
}
