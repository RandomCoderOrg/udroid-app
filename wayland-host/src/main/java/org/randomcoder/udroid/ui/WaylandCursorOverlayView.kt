package org.randomcoder.udroid.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

class WaylandCursorOverlayView(context: Context) : View(context) {
    private val fillPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
    private val strokePaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.BLACK
            strokeWidth = 1.5f
            strokeJoin = Paint.Join.ROUND
            strokeCap = Paint.Cap.ROUND
        }

    var shape: Int = 1

    fun setCursorShape(shape: Int) {
        if (this.shape == shape) return
        this.shape = shape
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val sx = w / 24f
        val sy = h / 24f
        canvas.save()
        canvas.scale(sx, sy)
        when (shape) {
            8 -> drawCrosshair(canvas)
            9, 10 -> drawTextCursor(canvas)
            13 -> drawMove(canvas)
            12, 11 -> drawArrow(canvas, copyMark = true)
            17 -> drawHand(canvas, closed = true)
            4 -> drawHand(canvas, closed = false)
            18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31 ->
                drawResize(canvas, shape)
            33, 34 -> drawZoom(canvas, zoomIn = shape == 33)
            32 -> drawMove(canvas)
            else -> drawArrow(canvas, copyMark = false)
        }
        canvas.restore()
    }

    private fun drawPath(canvas: Canvas, path: Path) {
        canvas.drawPath(path, fillPaint)
        canvas.drawPath(path, strokePaint)
    }

    private fun drawArrow(canvas: Canvas, copyMark: Boolean) {
        val path =
            Path().apply {
                moveTo(7f, 2f)
                lineTo(7f, 20f)
                lineTo(11.3f, 16f)
                lineTo(14.2f, 22.5f)
                lineTo(17.3f, 21f)
                lineTo(14.4f, 14.7f)
                lineTo(20.2f, 14.4f)
                close()
            }
        drawPath(canvas, path)
        if (copyMark) {
            val mark =
                Path().apply {
                    moveTo(2f, 3f)
                    lineTo(5f, 3f)
                    lineTo(5f, 9f)
                }
            canvas.drawPath(mark, strokePaint)
        }
    }

    private fun drawTextCursor(canvas: Canvas) {
        val path =
            Path().apply {
                moveTo(9f, 3f)
                lineTo(15f, 3f)
                moveTo(12f, 3f)
                lineTo(12f, 21f)
                moveTo(9f, 21f)
                lineTo(15f, 21f)
            }
        canvas.drawPath(path, strokePaint)
    }

    private fun drawCrosshair(canvas: Canvas) {
        val path =
            Path().apply {
                moveTo(12f, 2f)
                lineTo(12f, 22f)
                moveTo(2f, 12f)
                lineTo(22f, 12f)
            }
        canvas.drawPath(path, strokePaint)
        canvas.drawCircle(12f, 12f, 3f, strokePaint)
    }

    private fun drawMove(canvas: Canvas) {
        val path =
            Path().apply {
                moveTo(12f, 2f)
                lineTo(12f, 22f)
                moveTo(2f, 12f)
                lineTo(22f, 12f)
                moveTo(12f, 2f)
                lineTo(9.5f, 4.5f)
                moveTo(12f, 2f)
                lineTo(14.5f, 4.5f)
                moveTo(12f, 22f)
                lineTo(9.5f, 19.5f)
                moveTo(12f, 22f)
                lineTo(14.5f, 19.5f)
                moveTo(2f, 12f)
                lineTo(4.5f, 9.5f)
                moveTo(2f, 12f)
                lineTo(4.5f, 14.5f)
                moveTo(22f, 12f)
                lineTo(19.5f, 9.5f)
                moveTo(22f, 12f)
                lineTo(19.5f, 14.5f)
            }
        canvas.drawPath(path, strokePaint)
    }

    private fun drawHand(canvas: Canvas, closed: Boolean) {
        val path =
            Path().apply {
                moveTo(8f, 12f)
                lineTo(8f, 6f)
                quadTo(8f, 4f, 10f, 4f)
                quadTo(12f, 4f, 12f, 6f)
                lineTo(12f, 2f)
                quadTo(12f, 0f, 14f, 0f)
                quadTo(16f, 0f, 16f, 2f)
                lineTo(16f, 6f)
                lineTo(17f, 5f)
                quadTo(19f, 4f, 20f, 6f)
                lineTo(20f, 12f)
                quadTo(20f, 22f, 14f, 22f)
                lineTo(8f, 22f)
                quadTo(4f, 22f, 4f, 16f)
                close()
            }
        if (closed) {
            path.addRect(8f, 12f, 18f, 22f, Path.Direction.CW)
        }
        drawPath(canvas, path)
    }

    private fun drawResize(canvas: Canvas, shape: Int) {
        val path =
            Path().apply {
                val horizontal = shape in setOf(18, 25, 26, 28, 29, 30, 31)
                val vertical = shape in setOf(19, 22, 23, 27, 28, 29, 30, 31)
                if (horizontal) {
                    moveTo(2f, 12f)
                    lineTo(22f, 12f)
                    moveTo(2f, 12f)
                    lineTo(5f, 9f)
                    moveTo(2f, 12f)
                    lineTo(5f, 15f)
                    moveTo(22f, 12f)
                    lineTo(19f, 9f)
                    moveTo(22f, 12f)
                    lineTo(19f, 15f)
                }
                if (vertical) {
                    moveTo(12f, 2f)
                    lineTo(12f, 22f)
                    moveTo(12f, 2f)
                    lineTo(9f, 5f)
                    moveTo(12f, 2f)
                    lineTo(15f, 5f)
                    moveTo(12f, 22f)
                    lineTo(9f, 19f)
                    moveTo(12f, 22f)
                    lineTo(15f, 19f)
                }
            }
        canvas.drawPath(path, strokePaint)
    }

    private fun drawZoom(canvas: Canvas, zoomIn: Boolean) {
        val path =
            Path().apply {
                moveTo(3f, 3f)
                lineTo(15f, 3f)
                lineTo(15f, 15f)
                lineTo(3f, 15f)
                close()
                moveTo(15f, 15f)
                lineTo(22f, 22f)
                moveTo(9f, 6f)
                lineTo(9f, 12f)
                moveTo(6f, 9f)
                lineTo(12f, 9f)
                if (!zoomIn) {
                    moveTo(6f, 9f)
                    lineTo(12f, 9f)
                }
            }
        canvas.drawPath(path, strokePaint)
    }
}
