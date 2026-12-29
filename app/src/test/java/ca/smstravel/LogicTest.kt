package ca.smstravel

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class LogicTest {
    private val at = 1798359699000L // 2026-12-27T08:21:39Z
    private fun sms(body: String) = Msg(1, Msg.SMS, "+16045550100", body, at, at, 0)

    @Test fun backoffSchedule() {
        assertEquals(listOf(1L, 5, 15, 60, 180, 360, 360), (1..7).map { Logic.backoffMs(it) / 60_000 })
    }

    @Test fun messageFormat() {
        assertEquals("SMS from +16045550100\nhi\n2026-12-27 01:21:39 PT", Logic.telegramText(sms("hi")))
    }

    @Test fun longBodyIsTruncatedToTelegramLimit() {
        for (body in listOf("x".repeat(9000), "😀".repeat(4000), "a" + "😀".repeat(4000))) {
            val t = Logic.telegramText(sms(body))
            assertTrue(t.length in 4090..4096)
            assertTrue(t.contains("… [truncated]\n2026-12-27"))
            assertEquals(t, String(t.toByteArray())) // no split surrogate pair
        }
    }

    @Test fun logLineIsOneLineOfJson() {
        val line = Logic.logLine(sms("a\n\"b\""), mapOf("telegram" to "pending"))
        assertFalse(line.contains('\n'))
        val o = JSONObject(line)
        assertEquals("2026-12-27T01:21:39-07:00", o.getString("received_at"))
        assertEquals("a\n\"b\"", o.getString("body"))
        assertEquals("pending", o.getJSONObject("channels").getString("telegram"))
    }

    @Test fun earlierWintersUseStandardTime() {
        assertEquals("2026-01-15T04:00:00-08:00", Logic.iso(1768478400000L))
    }

    @Test fun rcsIsLabelled() {
        val m = sms("hi").copy(kind = Msg.RCS, sender = "Sam")
        assertTrue(Logic.text(m).startsWith("RCS from Sam\nhi\n"))
        assertEquals("rcs", JSONObject(Logic.logLine(m, emptyMap())).getString("via"))
    }

    @Test fun hashDependsOnEveryField() {
        val h = setOf(Logic.hash("a", "b", 1), Logic.hash("a", "b", 2), Logic.hash("a", "c", 1), Logic.hash("ab", "", 1))
        assertEquals(4, h.size)
        assertEquals(Logic.hash("a", "b", 1), Logic.hash("a", "b", 1))
    }

    @Test fun batteryAlertsOncePerLevel() {
        assertNull(Logic.batteryAlert(31, 100))
        assertEquals(30, Logic.batteryAlert(30, 100))
        assertNull(Logic.batteryAlert(20, 30))
        assertEquals(15, Logic.batteryAlert(15, 30))
        assertEquals(15, Logic.batteryAlert(9, 100))
        assertNull(Logic.batteryAlert(20, 15))
    }

    @Test fun secretsAreScrubbed() {
        assertEquals("url/bot***/x", Logic.scrub("url/bot123:abc/x", "123:abc", ""))
    }

    @Test fun spanIsReadable() {
        assertEquals("0 min", Logic.span(59_000))
        assertEquals("1 h 5 min", Logic.span(65 * 60_000L))
        assertEquals("4 d 3 h", Logic.span(99 * 3600_000L))
    }
}
