package br.espelho

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.accessibility.AccessibilityEvent

class TouchService : AccessibilityService() {
  companion object { @Volatile var me: TouchService? = null }
  override fun onServiceConnected() { me = this }
  override fun onDestroy() { me = null; super.onDestroy() }
  override fun onAccessibilityEvent(e: AccessibilityEvent?) {}
  override fun onInterrupt() {}

  // coordenadas de 0 a 1
  fun gesture(x: Float, y: Float, x2: Float, y2: Float, ms: Long) {
    val s = Point()
    @Suppress("DEPRECATION")
    getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(s)
    fun cx(v: Float) = v.coerceIn(0f, 1f) * (s.x - 1)
    fun cy(v: Float) = v.coerceIn(0f, 1f) * (s.y - 1)
    val path = Path().apply { moveTo(cx(x), cy(y)); lineTo(cx(x2), cy(y2)) }
    val stroke = GestureDescription.StrokeDescription(path, 0, ms.coerceIn(20, 2000))
    dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
  }
}
