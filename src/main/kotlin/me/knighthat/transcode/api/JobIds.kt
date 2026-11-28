package me.knighthat.transcode.api

import java.util.UUID

private val CANONICAL_UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/** Anything that is not exactly an id we could have issued is simply not found. */
fun parseJobId(text: String): UUID =
    if (CANONICAL_UUID.matches(text)) UUID.fromString(text) else throw ApiException.notFound()
