package io.github.a1175815821.chesspilot

/** Select or dismiss the actual menu on the live Rive board. */
internal class RivePromotionMenu(private val dbPieceIndices: Map<*, *>?) {
    sealed interface Choice {
        class Legacy(val select: () -> Unit) : Choice
        class DataBound(val finish: (Int) -> Unit) : Choice
    }

    fun choice(view: Any, pawnId: String, suffix: Char, column: Int): Choice? {
        val controller = Reflect.callMethod(view, "getController") ?: return null
        val artboard = Reflect.callMethod(controller, "getActiveArtboard") ?: return null
        val machines = Reflect.callMethod(view, "getStateMachines") as? List<*> ?: return null
        val chess = machines.filterNotNull().singleOrNull {
            Reflect.callMethod(it, "getName") == "chess_statemachine"
        } ?: return null
        val bindings = Reflect.callMethod(chess, "getViewModelInstance")
            ?: Reflect.callMethod(artboard, "getViewModelInstance")
        if (bindings != null) return dataBoundChoice(bindings, pawnId, column)

        val trigger = "promote_trigger_$suffix"
        val strings = arrayOf(String::class.java, String::class.java)
        val input = artboard.javaClass.getMethod("input", *strings).invoke(artboard, trigger, pawnId)
        if (input?.javaClass?.name != "app.rive.runtime.kotlin.core.SMITrigger") return null
        // This nested input follows the same Rive transition and promoted_event
        // as the corresponding menu button, including the closing animation.
        val fire = view.javaClass.getMethod("fireStateAtPath", *strings)
        return Choice.Legacy { fire.invoke(view, trigger, pawnId) }
    }

    private fun dataBoundChoice(bindings: Any, pawnId: String, column: Int): Choice? {
        val index = (dbPieceIndices?.get(pawnId) as? Number)?.toInt() ?: return null
        val pieces = property(bindings, "getListProperty", "pieces") ?: return null
        val pawn = pieces.javaClass.getMethod("get", Int::class.javaPrimitiveType).invoke(pieces, index) ?: return null
        val open = property(pawn, "getBooleanProperty", "promotion_in_progress_db_bool") ?: return null
        if (currentValue(open) != true) return null
        // The board owns a separate popup. Completing the pawn alone changes the
        // piece but leaves this column set and the popup intercepting the next tap.
        val popup = property(bindings, "getNumberProperty", "promoting_column_db_num") ?: return null
        fun popupColumn() = (currentValue(popup) as? Number)?.toFloat()
        if (popupColumn() != column.toFloat()) return null
        val pick = property(bindings, "getNumberProperty", "promoting_piece_type_db_num") ?: return null
        val complete = property(pawn, "getTriggerProperty", "complete_promotion_db_trig") ?: return null
        val setValue = pick.javaClass.getMethod("setValue", Any::class.java)
        return Choice.DataBound finish@{ piece ->
            // The controller's choice and reset callbacks can also update the
            // renderer. Do not overwrite a different menu's piece or column.
            val owner = popupColumn()
            if (owner != 0f && owner != column.toFloat()) return@finish
            try {
                setValue.invoke(pick, piece.toFloat())
                Reflect.callMethod(complete, "trigger")
            } finally {
                // Only release this popup. Never replay the promotion event.
                if (popupColumn() == column.toFloat()) setValue.invoke(popup, 0f)
            }
        }
    }

    /** Android Rive returns the flow's last value. Its normal frame poll
     * refreshes that value under the file lock before notifying observers. */
    private fun currentValue(property: Any): Any? {
        try {
            Reflect.callMethod(property, "pollChanges\$kotlin_release")
        } catch (_: NoSuchMethodException) {
            // Other runtime versions expose only the ordinary property getter.
        }
        return Reflect.callMethod(property, "getValue")
    }

    private fun property(model: Any, name: String, path: String): Any? =
        model.javaClass.getMethod(name, String::class.java).invoke(model, path)
}
