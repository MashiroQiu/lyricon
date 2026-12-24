package io.github.proify.lyricon.statusbarlyric.gesture

import android.content.Context
import android.content.res.Resources
import android.util.DisplayMetrics
import android.util.TypedValue
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewPropertyAnimator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.ArgumentMatchers.anyFloat
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.RETURNS_SELF
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockConstruction
import org.mockito.Mockito.mockStatic
import org.mockito.Mockito.`when`
import java.lang.reflect.Field

class LyricTouchControllerTest {
    private fun event(action: Int, rawX: Float, rawY: Float): MotionEvent {
        val e = mock(MotionEvent::class.java)
        `when`(e.actionMasked).thenReturn(action)
        `when`(e.rawX).thenReturn(rawX)
        `when`(e.rawY).thenReturn(rawY)
        // Simulate local coordinates shifted by translationX feedback so local event.x would fall short.
        `when`(e.x).thenReturn(rawX * 0.5f)
        `when`(e.y).thenReturn(rawY)
        return e
    }

    @Test
    fun horizontalSwipeUsesRawCoordinatesAndSuppressesSingleTap() {
        val context = mock(Context::class.java)
        val view = mock(View::class.java)
        val config = mock(ViewConfiguration::class.java)
        val animator = mock(ViewPropertyAnimator::class.java, RETURNS_SELF)
        val sysResources = mock(Resources::class.java)
        val metrics = DisplayMetrics().apply { density = 1f }
        `when`(sysResources.displayMetrics).thenReturn(metrics)
        `when`(view.context).thenReturn(context)
        `when`(view.animate()).thenReturn(animator)
        `when`(config.scaledTouchSlop).thenReturn(12)

        var capturedListener: GestureDetector.OnGestureListener? = null
        mockStatic(ViewConfiguration::class.java).use { vc ->
            mockStatic(Resources::class.java).use { res ->
                mockStatic(TypedValue::class.java).use { tv ->
                    mockConstruction(GestureDetector::class.java) { detector, ctx ->
                        capturedListener = ctx.arguments()[1] as GestureDetector.OnGestureListener
                        `when`(detector.onTouchEvent(any(MotionEvent::class.java))).thenReturn(true)
                    }.use {
                        vc.`when`<ViewConfiguration> { ViewConfiguration.get(context) }.thenReturn(config)
                        res.`when`<Resources> { Resources.getSystem() }.thenReturn(sysResources)
                        tv.`when`<Float> { TypedValue.applyDimension(anyInt(), anyFloat(), any(DisplayMetrics::class.java)) }
                            .thenAnswer { it.getArgument<Float>(1) }
                        val controller = LyricTouchController(view)
                        controller.isHapticEnabled = false
                        val gestures = mutableListOf<GestureType>()
                        controller.gestureListener = { gestures += it }

                        controller.onTouchEvent(event(MotionEvent.ACTION_DOWN, 100f, 20f))
                        // Move distance in rawX is -30px (> 24px threshold), whereas shifted event.x would only be -15px.
                        controller.onTouchEvent(event(MotionEvent.ACTION_MOVE, 70f, 20f))
                        val upEvent = event(MotionEvent.ACTION_UP, 70f, 20f)
                        controller.onTouchEvent(upEvent)

                        assertEquals(listOf(GestureType.SWIPE_LEFT), gestures)

                        // Subsequent single-tap callback must be suppressed because swipe already fired.
                        capturedListener!!.onSingleTapUp(upEvent)
                        assertEquals(listOf(GestureType.SWIPE_LEFT), gestures)

                        val swipeFlag: Field = LyricTouchController::class.java.getDeclaredField("isSwipeFired")
                        swipeFlag.isAccessible = true
                        assertTrue(swipeFlag.getBoolean(controller))
                    }
                }
            }
        }
    }
}
