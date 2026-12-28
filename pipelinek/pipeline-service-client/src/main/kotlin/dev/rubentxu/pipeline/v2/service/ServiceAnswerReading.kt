package dev.rubentxu.pipeline.v2.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * The readings of an answered document that every family of operations shares.
 *
 * One reading per shape of fact —text, number, long, boolean— so an answer cannot be read two
 * ways by two families, and a field that does not hold the shape it is read as is absent, never
 * defaulted into a value nobody sent.
 */

/** The string [key] holds, or null when it does not hold a string. */
internal fun JsonObject.string(key: String): String? = this[key]?.jsonPrimitive?.contentOrNull

/** The text [key] holds, or null when it holds a null, nothing, or something that is not a primitive. */
internal fun JsonObject.text(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

/** The number [key] holds, or null when it holds a null, nothing, or something that is not a number. */
internal fun JsonObject.number(key: String): Long? = text(key)?.toLongOrNull()

/** The boolean [key] holds, or null when it does not hold one. */
internal fun JsonObject.boolean(key: String): Boolean? =
    this[key]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()

/** The long [key] holds, or null when it does not hold one. */
internal fun JsonObject.long(key: String): Long? =
    this[key]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
