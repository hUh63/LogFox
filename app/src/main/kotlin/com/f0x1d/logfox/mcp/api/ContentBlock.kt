package com.f0x1d.logfox.mcp.api

import com.google.gson.JsonObject

/**
 * Content block of a tool result, MCP compatible.
 *
 * @param type one of [TYPE_TEXT], [TYPE_JSON], [TYPE_IMAGE]
 * @param text plain text payload for [TYPE_TEXT]
 * @param data structured payload for [TYPE_JSON]
 * @param base64 image payload for [TYPE_IMAGE]
 * @param mimeType MIME type of the image in [base64]
 */
data class ContentBlock(
    val type: String,
    val text: String? = null,
    val data: JsonObject? = null,
    val base64: String? = null,
    val mimeType: String? = null,
) {

    companion object {
        const val TYPE_TEXT = "text"
        const val TYPE_JSON = "json"
        const val TYPE_IMAGE = "image"

        fun text(value: String) = ContentBlock(type = TYPE_TEXT, text = value)

        fun json(value: JsonObject) = ContentBlock(type = TYPE_JSON, data = value)

        /**
         * An image the client can view directly. Used by `virtual_display preview`: a hidden
         * display is useless to an agent that cannot see it, and a base64 blob inside a text
         * answer made every client decode it by hand.
         */
        fun image(base64: String, mimeType: String) =
            ContentBlock(type = TYPE_IMAGE, base64 = base64, mimeType = mimeType)
    }
}
