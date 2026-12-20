package io.github.a1175815821.chesspilot

import java.lang.reflect.Modifier
import java.util.IdentityHashMap

/** Extract a single unambiguous six-field position, including an embedded
 * data-class string. Bound iteration as well as recursive descent. */
internal object FallbackFen {
    private val fen = Regex(
        """(?<![pnbrqkPNBRQK1-8/])(?:[pnbrqkPNBRQK1-8]{1,8}/){7}[pnbrqkPNBRQK1-8]{1,8} [wb] (?:-|[KQkq]{1,4}) (?:-|[a-h][36]) [0-9]{1,6} [0-9]{1,6}(?![0-9])"""
    )

    fun find(target: Any): String? {
        val seen = IdentityHashMap<Any, Boolean>()
        var left = 400
        var chars = 32_768
        var found: String? = null
        var conflict = false
        fun done() = left <= 0 || chars <= 0 || conflict || Thread.currentThread().isInterrupted
        fun visit(value: Any?, depth: Int) {
            if (done()) return
            left--
            if (value == null) return
            if (value is String) {
                if (value.length !in 23..chars) return
                chars -= value.length
                for (match in fen.findAll(value)) {
                    val candidate = match.value
                    if (found != null && candidate != found) {
                        conflict = true
                        return
                    }
                    found = candidate
                }
                return
            }
            if (depth >= 3 || seen.put(value, true) != null) return
            val next = depth + 1
            when (value) {
                is Iterable<*> -> {
                    val it = value.iterator()
                    while (!done() && it.hasNext()) visit(it.next(), next)
                }
                is Array<*> -> for (item in value) {
                    if (done()) break
                    visit(item, next)
                }
                is Map<*, *> -> {
                    val it = value.entries.iterator()
                    while (!done() && it.hasNext()) {
                        val entry = it.next()
                        visit(entry.key, next)
                        visit(entry.value, next)
                    }
                }
                else -> {
                    val type = value.javaClass
                    if (type.name.startsWith("java.") || type.name.startsWith("android.")) return
                    for (field in type.declaredFields) {
                        if (done()) break
                        if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                        try {
                            field.isAccessible = true
                            visit(field.get(value), next)
                        } catch (_: Exception) { }
                    }
                }
            }
        }
        visit(target, 0)
        return found.takeUnless { conflict }
    }
}
