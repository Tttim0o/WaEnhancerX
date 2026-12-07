package com.waenhancer.calls

import com.waenhancer.calls.CallRecordingRules.Rule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CallRecordingRulesTest {

    @Test
    fun entryForPhoneJids() {
        assertEquals("421900123456", CallRecordingRules.entryFor("421900123456@s.whatsapp.net"))
        assertEquals("421900123456", CallRecordingRules.entryFor("421900123456"))
        assertEquals("421900123456", CallRecordingRules.entryFor("421900123456:12@s.whatsapp.net"))
        assertEquals("421900123456", CallRecordingRules.entryFor("421900123456.0:3@s.whatsapp.net"))
        assertEquals("421900123456", CallRecordingRules.entryFor(" 421900123456@c.us "))
    }

    @Test
    fun entryForLids() {
        assertEquals("123456789012@lid", CallRecordingRules.entryFor("123456789012@lid"))
        assertEquals("123456789012@lid", CallRecordingRules.entryFor("123456789012:7@lid"))
    }

    @Test
    fun entryForRejectsGroupsAndJunk() {
        assertNull(CallRecordingRules.entryFor("120363000000000000@g.us"))
        assertNull(CallRecordingRules.entryFor("status@broadcast"))
        assertNull(CallRecordingRules.entryFor("123@newsletter"))
        assertNull(CallRecordingRules.entryFor(""))
        assertNull(CallRecordingRules.entryFor("   "))
        assertNull(CallRecordingRules.entryFor(null))
        assertNull(CallRecordingRules.entryFor("abc@s.whatsapp.net"))
    }

    @Test
    fun normalizeTypedNumbers() {
        assertEquals("421900123456", CallRecordingRules.normalizeNumber("+421 900 123 456"))
        assertEquals("421900123456", CallRecordingRules.normalizeNumber("00421-900-123-456"))
        assertEquals("421900123456", CallRecordingRules.normalizeNumber("421900123456"))
        assertNull(CallRecordingRules.normalizeNumber("12345"))
        assertNull(CallRecordingRules.normalizeNumber("1234567890123456"))
        assertNull(CallRecordingRules.normalizeNumber("call me"))
        assertNull(CallRecordingRules.normalizeNumber("42190012345x"))
        assertNull(CallRecordingRules.normalizeNumber(null))
    }

    @Test
    fun parseIsTolerant() {
        assertEquals(linkedSetOf("1", "2@lid", "3"), CallRecordingRules.parse("[\"1\", '2@lid' , 3, ,1]"))
        assertEquals(linkedSetOf<String>(), CallRecordingRules.parse(null))
        assertEquals(linkedSetOf<String>(), CallRecordingRules.parse("  "))
    }

    @Test
    fun withAndWithout() {
        var value = CallRecordingRules.with(null, "421900123456")
        assertEquals("421900123456", value)
        value = CallRecordingRules.with(value, "421900123456")
        assertEquals("421900123456", value)
        value = CallRecordingRules.with(value, "99@lid")
        assertEquals("421900123456,99@lid", value)
        assertEquals("99@lid", CallRecordingRules.without(value, "421900123456"))
        assertEquals("421900123456", CallRecordingRules.without(value, "99@lid"))
        assertEquals("a,b", CallRecordingRules.format(listOf("a", " b ", "a", "")))
    }

    @Test
    fun decideMatchesCandidates() {
        val always = "421900123456,123456789012345@lid"
        val never = "421911111111"
        assertEquals(Rule.ALWAYS, CallRecordingRules.decide(always, never, listOf("421900123456")))
        assertEquals(Rule.ALWAYS, CallRecordingRules.decide(always, never, listOf("123456789012345@lid", null)))
        assertEquals(Rule.NEVER, CallRecordingRules.decide(always, never, listOf("421911111111")))
        assertEquals(Rule.DEFAULT, CallRecordingRules.decide(always, never, listOf("421922222222")))
        assertEquals(Rule.DEFAULT, CallRecordingRules.decide(always, never, listOf(null)))
        assertEquals(Rule.DEFAULT, CallRecordingRules.decide(null, null, listOf("421900123456")))
    }

    @Test
    fun neverWinsOverAlways() {
        assertEquals(Rule.NEVER, CallRecordingRules.decide("777000111222@lid", "421900123456",
            listOf("777000111222@lid", "421900123456")))
        assertEquals(Rule.NEVER, CallRecordingRules.decide("421900123456", "421900123456",
            listOf("421900123456")))
    }

    @Test
    fun shortIdsNeverMatch() {
        // Fewer than five digits is not a phone number or LID, so it can never select a rule.
        assertNull(CallRecordingRules.entryFor("555@lid"))
        assertEquals(Rule.DEFAULT, CallRecordingRules.decide("555@lid", null, listOf("555@lid")))
    }

    @Test
    fun bareValuesWithDotsAreTypedNumbers() {
        assertNull(CallRecordingRules.entryFor("42190.0123456"))
        assertEquals(Rule.ALWAYS, CallRecordingRules.decide("421.900.123.456", null,
            listOf("421900123456@s.whatsapp.net")))
    }

    @Test
    fun decideToleratesRawJidsAndTypedEntries() {
        assertEquals(Rule.ALWAYS, CallRecordingRules.decide("+421 900 123 456", null,
            listOf("421900123456:3@s.whatsapp.net")))
    }
}
