// SPDX-License-Identifier: GPL-3.0-or-later

package com.ichi2.anki.ui.windows.reviewer.whiteboard

import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.View
import com.onyx.android.sdk.data.note.TouchPoint
import com.onyx.android.sdk.pen.RawInputCallback
import com.onyx.android.sdk.pen.TouchHelper
import com.onyx.android.sdk.pen.data.TouchPointList
import org.lsposed.hiddenapibypass.HiddenApiBypass
import timber.log.Timber

/**
 * Low-latency stylus input for Onyx BOOX e-ink devices, using the Onyx pen SDK ([TouchHelper]).
 *
 * While raw drawing is enabled the SDK reads the pen digitizer directly and renders the stroke
 * to the e-ink panel in a fast refresh mode, bypassing the normal Android draw/refresh cycle.
 * When the pen lifts, the SDK hands back the complete stroke, which is converted to a [Path]
 * and delivered via [onStroke] so it enters the regular whiteboard history (undo/redo/persistence).
 *
 * **Nothing in this class may be referenced on a non-BOOX device**: [WhiteboardView] only
 * instantiates it when [isSupported] is true, so the SDK classes are never loaded elsewhere.
 *
 * @param view the host view; stroke coordinates are relative to this view
 * @param excludeRects regions of [view] (e.g. the toolbar) where the pen must act as a normal touch
 * @param onStroke called on the main thread with a finished stroke
 */
internal class BooxInkController(
    private val view: View,
    private val excludeRects: () -> List<Rect>,
    private val onStroke: (Path) -> Unit,
) {
    private var touchHelper: TouchHelper? = null
    private var rawDrawingOpen = false
    private var lastLimit: Rect? = null
    private var lastExcludes: List<Rect> = emptyList()
    private var lastWidth = Float.NaN
    private var lastColor: Int? = null

    private val callback =
        object : RawInputCallback() {
            override fun onBeginRawDrawing(
                b: Boolean,
                touchPoint: TouchPoint,
            ) = Unit

            override fun onEndRawDrawing(
                b: Boolean,
                touchPoint: TouchPoint,
            ) = Unit

            override fun onRawDrawingTouchPointMoveReceived(touchPoint: TouchPoint) = Unit

            /** Called on a background thread once per stroke, at pen-up */
            override fun onRawDrawingTouchPointListReceived(touchPointList: TouchPointList) {
                val path = touchPointList.points.toPath() ?: return
                view.post { onStroke(path) }
            }

            // The pen's eraser end / stylus button are handled by the standard MotionEvent path
            override fun onBeginRawErasing(
                b: Boolean,
                touchPoint: TouchPoint,
            ) = Unit

            override fun onEndRawErasing(
                b: Boolean,
                touchPoint: TouchPoint,
            ) = Unit

            override fun onRawErasingTouchPointMoveReceived(touchPoint: TouchPoint) = Unit

            override fun onRawErasingTouchPointListReceived(touchPointList: TouchPointList) = Unit
        }

    /**
     * Brings the SDK in line with the current state of the view and tool.
     *
     * Raw drawing is only active while the user can actually draw with a brush: the view is
     * shown and focused (focus is lost while popups/dialogs are open, so the SDK doesn't
     * swallow pen taps meant for them) and the active tool is not the eraser.
     */
    fun refresh(tool: WhiteboardTool) {
        val shouldBeEnabled =
            view.isAttachedToWindow &&
                view.isShown &&
                view.hasWindowFocus() &&
                view.width > 0 &&
                view.height > 0 &&
                tool is WhiteboardTool.Brush
        try {
            if (!shouldBeEnabled) {
                touchHelper?.setRawDrawingEnabled(false)
                return
            }
            val helper = touchHelper ?: TouchHelper.create(view, callback).also { touchHelper = it }
            applyLimits(helper)
            tool as WhiteboardTool.Brush
            if (tool.width != lastWidth) {
                helper.setStrokeWidth(tool.width)
                lastWidth = tool.width
            }
            if (tool.color != lastColor) {
                helper.setStrokeColor(tool.color)
                lastColor = tool.color
            }
            helper.setRawDrawingEnabled(true)
        } catch (e: Throwable) {
            // Never let a vendor SDK problem take down the whiteboard: it still works without it
            Timber.w(e, "BOOX pen SDK failed")
        }
    }

    /** (Re)opens raw drawing if the drawable area or the excluded regions changed. */
    private fun applyLimits(helper: TouchHelper) {
        val limit = Rect().also { view.getLocalVisibleRect(it) }
        val excludes = excludeRects()
        if (rawDrawingOpen && limit == lastLimit && excludes == lastExcludes) return
        if (rawDrawingOpen) {
            helper.setRawDrawingEnabled(false)
            helper.closeRawDrawing()
        }
        helper.setLimitRect(limit, excludes)
        helper.openRawDrawing()
        rawDrawingOpen = true
        lastLimit = limit
        lastExcludes = excludes
    }

    fun release() {
        try {
            touchHelper?.setRawDrawingEnabled(false)
            touchHelper?.closeRawDrawing()
        } catch (e: Throwable) {
            Timber.w(e, "BOOX pen SDK failed to close")
        }
        touchHelper = null
        rawDrawingOpen = false
        lastLimit = null
        lastColor = null
        lastWidth = Float.NaN
    }

    companion object {
        private var hiddenApiBypassed = false

        /** BOOX devices report `ONYX` as their manufacturer. The pen SDK needs API 26+. */
        fun isSupported(): Boolean =
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                (Build.MANUFACTURER.equals("ONYX", ignoreCase = true) || Build.BRAND.equals("ONYX", ignoreCase = true))

        /**
         * The SDK reflects into hidden framework APIs, which are blocked from Android 9.
         * Must run before the first [TouchHelper] is created.
         */
        @Synchronized
        fun ensureHiddenApiBypass() {
            if (hiddenApiBypassed) return
            hiddenApiBypassed = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                try {
                    HiddenApiBypass.addHiddenApiExemptions("")
                } catch (e: Throwable) {
                    Timber.w(e, "Hidden API bypass failed")
                }
            }
        }

        /** Converts the pen samples into a smooth path, using the same technique as [SmoothPath]. */
        private fun List<TouchPoint>.toPath(): Path? {
            if (isEmpty()) return null
            val path = Path()
            var lastX = first().x
            var lastY = first().y
            path.moveTo(lastX, lastY)
            if (size == 1) {
                // A single tap: ensure non-zero length, as in WhiteboardView.commitCurrentStroke
                path.lineTo(lastX + 0.2f, lastY + 0.2f)
                return path
            }
            for (i in 1 until size) {
                val x = this[i].x
                val y = this[i].y
                path.quadTo(lastX, lastY, (lastX + x) / 2f, (lastY + y) / 2f)
                lastX = x
                lastY = y
            }
            path.lineTo(lastX, lastY)
            return path
        }
    }
}
