package studio.primeminutes.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import studio.primeminutes.core.reader.MeetingLanguage

/** Meeting / question language detection (Ask answers in the question's language). */
class MeetingLanguageTest {
    @Test fun detectsByScript() {
        assertEquals("en", MeetingLanguage.detect(listOf("so we'll go with the yellow casing and the rubber push buttons then, and the logo goes on the inside of the case")))
        assertEquals("zh", MeetingLanguage.detect(listOf("那我們就決定尾牙定在十二月十九號，地點在台北")))
        // A Chinese meeting with English terms stays Chinese.
        assertEquals("zh", MeetingLanguage.detect(listOf("這個 project 的 deadline 是下週五，UI 的部分要先給 PM 看過再說")))
        assertNull("too little to tell", MeetingLanguage.detect(listOf("OK", "好")))
        assertEquals("zh", MeetingLanguage.detect(listOf("会议决定采用新的方案并由小王负责跟进，下周再确认")))   // Simplified too
    }
}
