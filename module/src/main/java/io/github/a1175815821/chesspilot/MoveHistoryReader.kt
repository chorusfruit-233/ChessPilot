package io.github.a1175815821.chesspilot

import java.lang.reflect.Modifier

/**
 * The live model exposes a list of immutable moves, often shared across many
 * renders. Compare element identities, including replacements at the same
 * index. Never cache a live list, a failed conversion or a mutable model.
 * Calls are serialized by StateBridge.
 */
internal class MoveHistoryReader(private val getter: String) {
    private var objects: List<Any?> = emptyList()
    private var values: List<String> = emptyList()
    private var modelType: Class<*>? = null
    private var reusable = false

    fun clear() {
        objects = emptyList()
        values = emptyList()
    }

    fun read(source: List<*>): List<String> {
        if (source.isEmpty()) {
            clear()
            return emptyList()
        }
        // Bound both retained objects and the eventual socket frame.
        val moves = if (source.size <= LIMIT) source else source.subList(source.size - LIMIT, source.size)
        val type = moves.firstOrNull()?.javaClass ?: return emptyList()
        if (type !== modelType) {
            clear()
            modelType = type
            reusable = runCatching {
                type.superclass == Any::class.java && Modifier.isFinal(type.modifiers) &&
                    type.declaredFields.all { Modifier.isStatic(it.modifiers) || Modifier.isFinal(it.modifiers) }
            }.getOrDefault(false)
        }
        var index = 0
        var updated: ArrayList<String>? = null
        for (move in moves) {
            if (move == null) return emptyList()
            if (reusable && index < objects.size && move === objects[index]) {
                updated?.add(values[index])
            } else {
                val uci = Reflect.callMethod(move, getter) as? String ?: return emptyList()
                if (updated == null) {
                    updated = ArrayList(moves.size)
                    for (prior in 0 until index) updated.add(values[prior])
                }
                updated.add(uci)
            }
            index++
        }
        if (updated == null && values.size == index) return values
        val result = updated ?: values.take(index)
        if (reusable && moves.all { it?.javaClass === type }) {
            objects = moves.toList()
            values = result
        } else clear()
        return result
    }

    private companion object { const val LIMIT = 1024 }
}
