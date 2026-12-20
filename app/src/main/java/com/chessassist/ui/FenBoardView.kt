package com.chessassist.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/** A small, orientation-aware preview. The highlighted move belongs to this
 * exact position. Unchanged status refreshes do no parsing or drawing. */
class FenBoardView(context: Context) : View(context) {
    private val light = Paint().apply { color = 0xFFC3CFE0.toInt() }
    private val dark = Paint().apply { color = 0xFF687F9D.toInt() }
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        strokeJoin = Paint.Join.ROUND
    }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xF5FFC145.toInt()
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val frame = Path()
    private val head = Path()
    private val bounds = RectF()
    private val cells = CharArray(64) { ' ' }
    private var fen: String? = null
    private var color: String? = null
    private var move: String? = null
    private var valid = false
    private var cell = 0f
    private var baseline = 0f
    private var from = -1
    private var to = -1

    fun setFen(fen: String?, userColor: String?, recommendation: String? = null) {
        if (this.fen == fen && color == userColor && move == recommendation) return
        this.fen = fen
        color = userColor
        move = recommendation
        valid = fen != null && readPosition(fen)
        from = square(recommendation, 0)
        to = square(recommendation, 2)
        contentDescription = if (!valid) "尚无棋盘" else buildString {
            append(if (userColor == "b") "黑方视角" else "白方视角")
            append(if (fen?.substringAfter(' ')?.firstOrNull() == 'b') "，黑方走棋" else "，白方走棋")
            if (recommendation != null) append("，推荐 $recommendation")
            append("，点按放大")
        }
        isClickable = valid
        invalidate()
    }

    private fun readPosition(value: String): Boolean {
        cells.fill(' ')
        var row = 0
        var file = 0
        for (ch in value) {
            when (ch) {
                ' ' -> break
                '/' -> {
                    if (file != 8 || ++row >= 8) return false
                    file = 0
                }
                in '1'..'8' -> file += ch - '0'
                in "prnbqkPRNBQK" -> {
                    if (file >= 8) return false
                    cells[row * 8 + file++] = ch
                }
                else -> return false
            }
            if (file > 8) return false
        }
        return row == 7 && file == 8
    }

    private fun square(uci: String?, offset: Int): Int {
        if (uci == null || uci.length !in 4..5) return -1
        val file = uci[offset] - 'a'
        val row = '8' - uci[offset + 1]
        if (file !in 0..7 || row !in 0..7) return -1
        return oriented(row * 8 + file)
    }

    private fun oriented(index: Int) = if (color == "b") 63 - index else index

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val size = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY)
            min(width, MeasureSpec.getSize(heightMeasureSpec)) else width
        setMeasuredDimension(size, size)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        cell = min(w, h) / 8f
        val radius = min(12f * resources.displayMetrics.density, cell * 0.65f)
        frame.reset()
        bounds.set(0f, 0f, w.toFloat(), h.toFloat())
        frame.addRoundRect(bounds, radius, radius, Path.Direction.CW)
        ink.textSize = cell * 0.86f
        baseline = -(ink.ascent() + ink.descent()) / 2f
        ink.strokeWidth = cell * 0.072f
    }

    override fun onDraw(canvas: Canvas) {
        canvas.save()
        canvas.clipPath(frame)
        val highlight = valid && from >= 0 && to >= 0 && from != to
        light.color = if (valid) 0xFFC8D4E4.toInt() else 0xFF354458.toInt()
        dark.color = if (valid) 0xFF667F9E.toInt() else 0xFF263346.toInt()
        for (index in 0..63) {
            val file = index % 8
            val row = index / 8
            val x = file * cell
            val y = row * cell
            val paint = if ((row + file) % 2 == 0) light else dark
            canvas.drawRect(x, y, x + cell, y + cell, paint)
            if (highlight && (index == from || index == to)) {
                arrow.style = Paint.Style.FILL
                arrow.color = if (index == to) 0xDDFDB731.toInt() else 0xA6FFDC7B.toInt()
                canvas.drawRect(x, y, x + cell, y + cell, arrow)
            }
            if (!valid) continue
            val piece = cells[oriented(index)]
            if (piece == ' ') continue
            val cx = x + cell / 2f
            val cy = y + cell / 2f + baseline
            val mark = glyph(piece)
            if (piece.isUpperCase()) {
                ink.style = Paint.Style.STROKE
                ink.color = 0xFF192433.toInt()
                canvas.drawText(mark, cx, cy, ink)
            }
            ink.style = Paint.Style.FILL
            ink.color = if (piece.isUpperCase()) 0xFFFFFFFF.toInt() else 0xFF0E1521.toInt()
            canvas.drawText(mark, cx, cy, ink)
        }
        if (!valid) {
            ink.style = Paint.Style.FILL
            ink.color = 0xFF16202D.toInt()
            canvas.drawCircle(4f * cell, 4f * cell, 1.8f * cell, ink)
            ink.color = Ui.GOLD
            ink.textSize = cell * 2.2f
            canvas.drawText("♞", 4f * cell, 4f * cell - (ink.ascent() + ink.descent()) / 2f, ink)
            ink.textSize = cell * 0.86f
        } else if (highlight) {
            drawArrow(canvas)
        }
        canvas.restore()
    }

    private fun drawArrow(canvas: Canvas) {
        val x = (from % 8 + 0.5f) * cell
        val y = (from / 8 + 0.5f) * cell
        val dx = (to % 8 - from % 8) * cell
        val dy = (to / 8 - from / 8) * cell
        val length = hypot(dx, dy)
        val ux = dx / length
        val uy = dy / length
        val endX = x + dx - ux * cell * 0.1f
        val endY = y + dy - uy * cell * 0.1f
        val baseX = endX - ux * cell * 0.35f
        val baseY = endY - uy * cell * 0.35f
        head.reset()
        head.moveTo(baseX - uy * cell * 0.26f, baseY + ux * cell * 0.26f)
        head.lineTo(endX, endY)
        head.lineTo(baseX + uy * cell * 0.26f, baseY - ux * cell * 0.26f)
        head.close()
        for (outline in 1 downTo 0) {
            arrow.color = if (outline == 1) 0xC0573500.toInt() else 0xFFFFCC4F.toInt()
            arrow.strokeWidth = cell * (0.14f + outline * 0.09f)
            canvas.drawLine(x + ux * cell * 0.27f, y + uy * cell * 0.27f, baseX, baseY, arrow)
            arrow.style = if (outline == 1) Paint.Style.FILL_AND_STROKE else Paint.Style.FILL
            arrow.strokeWidth = cell * 0.08f
            canvas.drawPath(head, arrow)
        }
    }

    private fun glyph(piece: Char) = when (piece.lowercaseChar()) {
        'k' -> "♚"
        'q' -> "♛"
        'r' -> "♜"
        'b' -> "♝"
        'n' -> "♞"
        else -> "♟"
    }
}
