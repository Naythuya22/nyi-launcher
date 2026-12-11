package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.7: read-only screen capture payload shape (POST /api/screen/result). */
class ScreenJsonTest {

    private fun element(
        text: String?,
        password: Boolean = false,
    ) = ScreenElement(
        text = text,
        desc = null,
        cls = "TextView",
        x1 = 10,
        y1 = 20,
        x2 = 110,
        y2 = 60,
        clickable = true,
        editable = password,
        checked = false,
        password = password,
    )

    @Test
    fun `result json carries id package size elements and image`() {
        val json = ScreenJson.resultJson(
            id = "req-1",
            pkg = "com.example.app",
            width = 1220,
            height = 2712,
            elements = listOf(element("မင်္ဂလာပါ"), element(null, password = true)),
            imageB64 = "aGVsbG8=",
        )
        val parsed = MiniJson.parse(json) as Map<*, *>
        assertEquals("req-1", parsed["id"])
        assertEquals("com.example.app", parsed["package"])
        assertEquals(1220.0, parsed["width"])
        assertEquals(2712.0, parsed["height"])
        assertEquals("aGVsbG8=", parsed["image_b64"])
        val elements = parsed["elements"] as List<*>
        assertEquals(2, elements.size)
        val first = elements[0] as Map<*, *>
        assertEquals("မင်္ဂလာပါ", first["text"])
        assertEquals("TextView", first["cls"])
        assertEquals(10.0, first["x1"])
        assertEquals(60.0, first["y2"])
        assertEquals(true, first["clickable"])
        assertEquals(false, first["password"])
    }

    @Test
    fun `password element sends null text and password flag`() {
        val json = ScreenJson.resultJson(
            id = "req-2",
            pkg = null,
            width = 0,
            height = 0,
            elements = listOf(element(null, password = true)),
            imageB64 = null,
        )
        val parsed = MiniJson.parse(json) as Map<*, *>
        assertNull(parsed["package"])
        assertNull(parsed["image_b64"])
        val elements = parsed["elements"] as List<*>
        assertEquals(1, elements.size)
        val password = elements[0] as Map<*, *>
        assertTrue(password.containsKey("text"))
        assertNull(password["text"])
        assertEquals(true, password["password"])
        assertEquals(true, password["editable"])
    }

    @Test
    fun `quotes newlines and backslashes are escaped`() {
        val tricky = "say \"hi\"\npath\\to\ttab"
        val json = ScreenJson.resultJson(
            id = "req-3",
            pkg = "com.example",
            width = 100,
            height = 200,
            elements = listOf(element(tricky)),
            imageB64 = null,
        )
        val parsed = MiniJson.parse(json) as Map<*, *>
        val elements = parsed["elements"] as List<*>
        assertEquals(1, elements.size)
        assertEquals(tricky, (elements[0] as Map<*, *>)["text"])
    }

    @Test
    fun `error json carries only id and error`() {
        val parsed = MiniJson.parse(
            ScreenJson.errorJson("req-4", "no active window"),
        ) as Map<*, *>
        assertEquals(2, parsed.size)
        assertEquals("req-4", parsed["id"])
        assertEquals("no active window", parsed["error"])
    }
}
