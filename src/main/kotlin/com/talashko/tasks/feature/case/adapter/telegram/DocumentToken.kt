package com.talashko.tasks.feature.case.adapter.telegram

import java.security.MessageDigest

/**
 * A short, stable callback token for a document, derived from its NAME - the
 * document's natural key, since the table is keyed by (case_id, name) with no
 * surrogate id (see V1__cases.sql: documents is WITHOUT ROWID).
 *
 * Why a token and not the row's position: a menu button lives in a Telegram
 * message that stays on screen and tappable forever. Addressing a document by
 * its index in the rendered list is only safe while that list never reorders -
 * but adding a document reshuffles a name-sorted list, so a stale button would
 * silently toggle a DIFFERENT document. A name-derived token is immune: it is
 * the same whatever else was added or ticked, so a button always addresses its
 * own document, exactly the stable-id discipline actions get from [ActionId].
 *
 * The raw name cannot go in the callback directly: it may exceed Telegram's
 * 64-byte limit (which would throw when the Button is built) or contain a colon
 * (which the router uses as the param separator). 8 bytes of SHA-256 is
 * colon-free, fixed-width, far under the limit, and collision within one case's
 * handful of documents is effectively impossible.
 */
internal fun documentToken(name: String): String =
    MessageDigest.getInstance("SHA-256")
        .digest(name.toByteArray(Charsets.UTF_8))
        .take(8)
        .joinToString("") { "%02x".format(it) }
