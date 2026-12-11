package com.kohtet.nyi

/**
 * Pure model + JSON building for one screen capture (v0.7, read-only
 * screen vision). No Android imports so the payload shape is
 * JVM-testable, same reason MiniJson exists.
 *
 * Privacy rule baked into the shape: a password node's [ScreenElement.text]
 * is always null (the service never reads it into the element) and
 * [ScreenElement.password] is true, so the server/model only learns
 * "a password field exists here", never what is typed in it.
 */
data class ScreenElement(
    val text: String?,
    val desc: String?,
    val cls: String,
    val x1: Int,
    val y1: Int,
    val x2: Int,
    val y2: Int,
    val clickable: Boolean,
    val editable: Boolean,
    val checked: Boolean,
    val password: Boolean,
)

object ScreenJson {

    /** POST /api/screen/result body for a successful capture. */
    fun resultJson(
        id: String,
        pkg: String?,
        width: Int,
        height: Int,
        elements: List<ScreenElement>,
        imageB64: String?,
    ): String {
        val sb = StringBuilder()
        sb.append("{\"id\":").append(quoted(id))
        sb.append(",\"package\":").append(quoted(pkg))
        sb.append(",\"width\":").append(width)
        sb.append(",\"height\":").append(height)
        sb.append(",\"elements\":[")
        elements.forEachIndexed { index, el ->
            if (index > 0) sb.append(',')
            sb.append("{\"text\":").append(quoted(el.text))
            sb.append(",\"desc\":").append(quoted(el.desc))
            sb.append(",\"cls\":").append(quoted(el.cls))
            sb.append(",\"x1\":").append(el.x1)
            sb.append(",\"y1\":").append(el.y1)
            sb.append(",\"x2\":").append(el.x2)
            sb.append(",\"y2\":").append(el.y2)
            sb.append(",\"clickable\":").append(el.clickable)
            sb.append(",\"editable\":").append(el.editable)
            sb.append(",\"checked\":").append(el.checked)
            sb.append(",\"password\":").append(el.password)
            sb.append('}')
        }
        sb.append("],\"image_b64\":").append(quoted(imageB64))
        sb.append('}')
        return sb.toString()
    }

    /** POST /api/screen/result body when capture itself failed. */
    fun errorJson(id: String, error: String): String =
        "{\"id\":${quoted(id)},\"error\":${quoted(error)}}"

    private fun quoted(value: String?): String =
        if (value == null) "null" else "\"${escape(value)}\""

    fun escape(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) {
                    sb.append("\\u")
                    sb.append(c.code.toString(16).padStart(4, '0'))
                } else {
                    sb.append(c)
                }
            }
        }
        return sb.toString()
    }
}
