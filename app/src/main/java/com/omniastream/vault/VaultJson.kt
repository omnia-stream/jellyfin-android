/*
 * Omnia additions to jellyfin-android.
 * Copyright (C) 2026 Omnia Stream, LLC
 * GPL-2.0-or-later. See LICENSE.md.
 */
package com.omniastream.vault

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal object VaultJson {
    /** {"name": string, "type": string, "size": integer} or null. */
    fun parseInfo(json: String): VaultCrypto.FileInfo? = try {
        val o = Json.parseToJsonElement(json) as? JsonObject ?: return null
        val name = o["name"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        val type = o["type"]?.jsonPrimitive?.takeIf { it.isString }?.contentOrNull
        val size = o["size"]?.jsonPrimitive?.takeIf { !it.isString }?.longOrNull
        if (name == null || type == null || size == null || size < 0) null else VaultCrypto.FileInfo(name, type, size)
    } catch (e: IllegalArgumentException) {
        null
    }

    /** {"name","type","size"} in that order, as the website writes it. */
    fun infoJson(info: VaultCrypto.FileInfo): String = buildJsonObject {
        put("name", info.name)
        put("type", info.type)
        put("size", info.size)
    }.toString()
}
