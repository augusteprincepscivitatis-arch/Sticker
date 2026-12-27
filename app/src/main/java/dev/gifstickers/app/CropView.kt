package dev.gifstickers.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import dev.gifstickers.app.core.Framing
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Shows the (animated) GIF inside the output square as [framing] places it. When
 * [interactive], drag moves it and pinch zooms it, and the parts that fall outside the
 * square are shown dimmed so you can see what gets cut.
 */
class CropView(context: Context, private val interactive: Boolean) : View(context) {

    var drawable: Drawable? = null
        set(v) {
            (field as? AnimatedImageDrawable)?.stop()
            field?.callback = null
            field = v
            v?.callback = this
            (v as? AnimatedImageDrawable)?.start()
            invalidate()
        }

    var framing: Framing = Framing.stretch()
        set(v) {
            field = v
            invalidate()
        }

    /** Called when the user drags or pinches. */
    var onUserChange: (() -> Unit)? = null

    private val square = RectF()
    private val imgRect = Rect()
    private val shape = RectF()
    private val clip = Path()
    private val checker = Paint().apply { shader = checkerShader(context) }
    private val fill = Paint()
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2).toFloat()
        color = context.themeColor(android.R.attr.colorAccent)
    }

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val cx = (detector.focusX - square.left) / square.width()
            val cy = (detector.focusY - square.top) / square.height()
            framing = framing.scaled(detector.scaleFactor, cx, cy)
            onUserChange?.invoke()
            return true
        }
    })
    private var activePointer = -1
    private var lastX = 0f
    private var lastY = 0f

    override fun verifyDrawable(who: Drawable): Boolean = who === drawable || super.verifyDrawable(who)

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return super.onTouchEvent(event)
        scaler.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointer = event.getPointerId(0)
                lastX = event.x
                lastY = event.y
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(activePointer)
                if (i >= 0) {
                    val x = event.getX(i)
                    val y = event.getY(i)
                    if (!scaler.isInProgress && square.width() > 0) {
                        framing = framing.moved((x - lastX) / square.width(), (y - lastY) / square.height())
                        onUserChange?.invoke()
                    }
                    lastX = x
                    lastY = y
                }
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val up = event.actionIndex
                if (event.getPointerId(up) == activePointer) {
                    val other = if (up == 0) 1 else 0
                    activePointer = event.getPointerId(other)
                    lastX = event.getX(other)
                    lastY = event.getY(other)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activePointer = -1
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val pad = context.dp(if (interactive) 28 else 8).toFloat()
        val side = min(width, height) - 2 * pad
        if (side <= 0f) return
        val l = (width - side) / 2
        val t = (height - side) / 2
        square.set(l, t, l + side, t + side)
        val f = framing
        imgRect.set(
            (l + f.left * side).roundToInt(), (t + f.top * side).roundToInt(),
            (l + f.right * side).roundToInt(), (t + f.bottom * side).roundToInt(),
        )
        val d = drawable

        // what falls outside the square, dimmed (via a layer: changing the drawable's own
        // alpha every frame would make it invalidate itself in a loop)
        if (d != null && interactive) {
            d.bounds = imgRect
            val layer = canvas.saveLayerAlpha(
                imgRect.left.toFloat(), imgRect.top.toFloat(), imgRect.right.toFloat(), imgRect.bottom.toFloat(), 60,
            )
            d.draw(canvas)
            canvas.restoreToCount(layer)
        }

        canvas.drawRect(square, checker) // transparent areas show as a checkerboard

        canvas.save()
        clip.reset()
        if (f.rounded) {
            if (Color.alpha(f.background) > 0) shape.set(square)
            else shape.set(max(square.left, imgRect.left.toFloat()), max(square.top, imgRect.top.toFloat()),
                min(square.right, imgRect.right.toFloat()), min(square.bottom, imgRect.bottom.toFloat()))
            val r = 0.1f * min(shape.width(), shape.height())
            clip.addRoundRect(shape, r, r, Path.Direction.CW)
        } else {
            clip.addRect(square, Path.Direction.CW)
        }
        canvas.clipPath(clip)
        if (Color.alpha(f.background) > 0) {
            fill.color = f.background
            canvas.drawRect(square, fill)
        }
        if (d != null) {
            d.bounds = imgRect
            d.draw(canvas)
        }
        canvas.restore()

        if (interactive) canvas.drawRect(square, border)
    }
}
