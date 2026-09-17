package com.talashko.tasks.feature.case.usecase

import kotlin.math.abs

/**
 * "40000" -> "40 000 ₽": whole rubles with a thin-space thousands group, done by
 * hand so it never depends on the JVM locale. Shared by the export use cases.
 *
 * Sign-safe: the grouping runs on the magnitude and the "-" is prepended, so a
 * negative (a dashboard "Остаток" when a client overpaid) reads "-300 000 ₽", not
 * "- 300 000 ₽". [n] is widened to Long first so abs() cannot overflow.
 */
internal fun rubles(n: Int): String {
    val grouped = abs(n.toLong()).toString().reversed().chunked(3).joinToString(" ").reversed()
    return "${if (n < 0) "-" else ""}$grouped ₽"
}
