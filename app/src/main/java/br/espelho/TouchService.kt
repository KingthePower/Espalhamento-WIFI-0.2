package br.espelho

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class TouchService : AccessibilityService() {
  companion object { @Volatile var me: TouchService? = null }

  override fun onServiceConnected() { me = this }
  override fun onUnbind(intent: Intent?): Boolean { me = null; return super.onUnbind(intent) }
  override fun onDestroy() { me = null; super.onDestroy() }
  override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
  override fun onInterrupt() {}

  /** Substitui o conteúdo do campo focado. */
  fun type(value: String): Boolean {
    val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
    return node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
      putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
    })
  }

  // coordenadas de 0 a 1
  fun gesture(x: Float, y: Float, x2: Float, y2: Float, ms: Long): Boolean {
    val size = Point()
    @Suppress("DEPRECATION")
    getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
    fun cx(v: Float) = v.coerceIn(0f, 1f) * (size.x - 1)
    fun cy(v: Float) = v.coerceIn(0f, 1f) * (size.y - 1)
    val path = Path().apply { moveTo(cx(x), cy(y)); lineTo(cx(x2), cy(y2)) }
    val stroke = GestureDescription.StrokeDescription(path, 0L, ms.coerceIn(20L, 2000L))
    return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
  }
}
