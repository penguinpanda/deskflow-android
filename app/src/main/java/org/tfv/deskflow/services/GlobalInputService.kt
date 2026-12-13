/*
 * MIT License
 *
 * Copyright (c) 2025 Jonathan Glanz
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all
 * copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
 * SOFTWARE.
 */

package org.tfv.deskflow.services

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.PointF
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import arrow.core.raise.catch
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.tfv.deskflow.R
import org.tfv.deskflow.client.events.KeyboardEvent
import org.tfv.deskflow.client.events.MouseEvent
import org.tfv.deskflow.client.events.ScreenEvent
import org.tfv.deskflow.client.models.ClipboardData
import org.tfv.deskflow.client.util.logging.KLoggingManager
import org.tfv.deskflow.components.GlobalKeyboardManager
import org.tfv.deskflow.ext.canDrawOverlays
import org.tfv.deskflow.ext.getScreenSize
import org.tfv.deskflow.ext.sendServiceConnectionEvent

@OptIn(kotlin.concurrent.atomics.ExperimentalAtomicApi::class)
@SuppressLint("ServiceCast", "NewApi")
class GlobalInputService : AccessibilityService() {

  private var pickerShownForPackage: String? = null

  /** Client responsible for communicating with the connection service. */
  private lateinit var serviceClient: ConnectionServiceClient

  /**
   * Keyboard manager for handling keyboard events, calculating state and
   * triggering actions.
   */
  private lateinit var keyboardManager: GlobalKeyboardManager

  private val clipboard by lazy {
    getSystemService(ClipboardManager::class.java)
  }

  private val imeManager by lazy {
    getSystemService(InputMethodManager::class.java)
  }

  private val notificationManager by lazy {
    getSystemService(NotificationManager::class.java)
  }

  /**
   * Flow to observe if the home screen is currently active. This is used to
   * determine if the current screen is the home screen.
   * > Example: Used for checking if the user is on the home screen in the
   * > global input service.
   */
  private val isHomeScreenActiveFlow = MutableStateFlow(false)

  /** Check if the home screen is currently active. */
  private val isHomeScreenActive: Boolean
    get() = isHomeScreenActiveFlow.value

  /**
   * Set of known home packages. Populated when the service is connected via
   * `fetchHomePackages`.
   */
  private val knownHomePackages = mutableSetOf<String>()

  private val activePackageName: String?
    get() = rootInActiveWindow?.packageName?.toString()

  private val keyboardWindowInfo: AccessibilityWindowInfo?
    get() =
      windows.find { it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD }

  private val isKeyboardOpened: Boolean
    get() = keyboardWindowInfo != null

  /**
   * Flag to indicate if a global input action is currently pending. This is
   * used to prevent multiple gestures from being dispatched at the same time.
   */
  @Volatile private var globalInputPending = false

  /**
   * Handler for posting global input actions to the main thread. This is used
   * to ensure that gestures are dispatched on the main thread.
   */
  private val globalInputHandler = Handler(Looper.getMainLooper())

  /**
   * Callback for gesture results. This is used to handle the completion or
   * cancellation of gestures.
   */
  private val gestureResultCallback =
    object : GestureResultCallback() {
      override fun onCompleted(gestureDescription: GestureDescription) {
        super.onCompleted(gestureDescription)
        globalInputPending = false
        log.info {
          "gesture completed strokes=${gestureDescription.strokeCount} " +
            "after=${android.os.SystemClock.uptimeMillis() - lastGestureAt}ms " +
            "label=$lastGestureLabel"
        }
      }

      override fun onCancelled(gestureDescription: GestureDescription) {
        super.onCancelled(gestureDescription)
        globalInputPending = false
        log.warn {
          "gesture CANCELLED strokes=${gestureDescription.strokeCount} " +
            "after=${android.os.SystemClock.uptimeMillis() - lastGestureAt}ms " +
            "label=$lastGestureLabel"
        }
      }
    }

  /**
   * Layout parameters for the mouse pointer view. This is used to position the
   * mouse pointer on the screen.
   */
  private lateinit var mousePointerLayout: WindowManager.LayoutParams

  /**
   * View for the mouse pointer. This is the view that will be displayed on the
   * screen to represent the mouse pointer.
   */
  private lateinit var mousePointerView: View

  /**
   * Flag to indicate if the mouse pointer is currently visible. This is used to
   * control the visibility of the mouse pointer view.
   */
  @Volatile private var mousePointerVisible = false
  private var mouseEventCount = 0
  private var keyEventCount = 0
  private var wheelAccumulator = 0

  /** 虚拟 HID 桥接，连上后所有输入都走系统原生输入栈。 */
  private val uhidBridge = UhidBridgeClient()
  private var uhidX = -1
  private var uhidY = -1
  private var lastGestureAt = 0L
  private var lastGestureLabel = ""
  private val logWarnedNoOverlay = java.util.concurrent.atomic.AtomicBoolean(false)

  /**
   * Drag state. Android has no mouse-drag concept, and this device does not honour
   * StrokeDescription.continueStroke(), so a held button is recorded while it moves and replayed
   * as one ordinary stroke when it is released. A single-stroke gesture is the same mechanism that
   * makes clicks work here, so it is the reliable option.
   */
  private var dragActive = false
  private var dragDownAt = 0L
  private var dragFirstMoveAt = 0L
  private var dragStartX = 0f
  private var dragStartY = 0f
  private val dragPoints = mutableListOf<PointF>()

  private val keyboardWasOpen = AtomicBoolean(false)

  /** WindowManager instance for managing the mouse pointer view. */
  private lateinit var windowManager: WindowManager

  private val serviceScope =
    CoroutineScope(SupervisorJob() + Dispatchers.Default)

  private fun createNotificationChannel() {

    val name =
      resources.getText(R.string.global_input_service_notification_channel_name)
    val desc =
      resources.getText(
        R.string.global_input_service_notification_channel_description
      )
    val importance = NotificationManager.IMPORTANCE_DEFAULT
    val chan =
      NotificationChannel(CHANNEL_ID, name, importance).apply {
        description = desc.toString()
      }
    notificationManager.createNotificationChannel(chan)
  }

  private fun sendStatusNotification(
    text: String,
    customizer: (NotificationCompat.Builder.() -> Unit)? = null,
  ) {
    if (
      ContextCompat.checkSelfPermission(
        this,
        Manifest.permission.POST_NOTIFICATIONS,
      ) != PackageManager.PERMISSION_GRANTED
    ) {
      log.warn {
        "POST_NOTIFICATIONS permission not granted, cannot send notification."
      }
      return
    }
    val notificationBuilder =
      NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(R.drawable.deskflow_icon_fit) // your icon
        .setContentTitle(
          resources.getText(
            R.string.global_input_service_notification_channel_name
          )
        )
        .setContentText(text)
        .setPriority(NotificationCompat.PRIORITY_HIGH)
    if (customizer != null) {
      customizer(notificationBuilder)
    }

    val notification = notificationBuilder.build()
    // TODO: Add action to open keyboard settings
    NotificationManagerCompat.from(this)
      .notify(NOTIF_IME_NOT_SETUP_ID, notification)
  }

  /**
   * InputMethodManager.getCurrentInputMethodInfo() only exists on Android 13+.
   * On Android 12 it throws NoSuchMethodError (an Error, not an Exception), which used to kill
   * the whole accessibility service and make the pointer disappear.
   */
  private val currentImeInfo: InputMethodInfo?
    get() =
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        imeManager.currentInputMethodInfo
      } else {
        val currentId =
          android.provider.Settings.Secure.getString(
            contentResolver,
            android.provider.Settings.Secure.DEFAULT_INPUT_METHOD,
          )
        imeManager.inputMethodList.firstOrNull { it.id == currentId }
      }

  private fun isDeskflowKeyboardActive(
    imeInfo: InputMethodInfo? = currentImeInfo
  ): Boolean {
    return imeInfo?.let { current -> deskflowImeInfo?.id == current.id }
      ?: false
  }

  @SuppressLint("NewApi")
  private fun checkIMESetup() {
    // Do not hijack the input method any more: with the virtual HID keyboard the tablet must keep
    // its own IME (pinyin etc.), and even in accessibility fallback the user can toggle manually
    // with Ctrl+Space. Switching automatically kept stealing Chinese input.
    return
    val kbOpen = isKeyboardOpened
    val kbWasOpen = keyboardWasOpen.load()
    if (!kbOpen) {
      keyboardWasOpen.store(false)
      return
    }

    if (kbWasOpen) return

    if (!serviceClient.state.isConnected) return

    keyboardWasOpen.store(true)

    val imeInfo = currentImeInfo
    if (imeInfo != null) {
      log.debug { "Current IME: ${imeInfo.packageName}" }
      when {
        isDeskflowKeyboardActive(imeInfo) -> {
          log.debug { "Current IME is deskflow, no action needed." }
        }
        !isDeskflowImeEnabled -> {
          log.warn { "IME is not enabled, showing notification." }
          sendStatusNotification(
            resources.getString(
              R.string.global_input_service_notification_ime_not_setup
            )
          ) {
            setContentIntent(
              PendingIntent.getActivity(
                this@GlobalInputService,
                0,
                Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS),
                PendingIntent.FLAG_IMMUTABLE,
              )
            )
          }
        }
        with(activePackageName) {
          this == null || pickerShownForPackage == this
        } -> {
          log.debug {
            "IME picker was already shown for package $pickerShownForPackage"
          }
        }
        else -> {
          log.debug {
            "IME is enabled, but not active. Previous picker was shown for package $pickerShownForPackage"
          }

          pickerShownForPackage = activePackageName
          val imeId = deskflowImeInfo?.id
          if (
            imeId != null && softKeyboardController.switchToInputMethod(imeId)
          ) {
            log.debug { "softKeyboardController set IME to $imeId" }
            return
          }

          imeManager.showInputMethodPicker()
        }
      }
    } else {
      log.warn { "No current IME found." }
    }
  }

  @SuppressLint("RtlHardcoded")
  override fun onCreate() {
    super.onCreate()
    log.debug { "onCreate:${GlobalInputService::class.simpleName}" }

    createNotificationChannel()

    uhidBridge.start()
    keyboardManager = GlobalKeyboardManager(this)
    serviceScope.launch {
      keyboardManager.actionFlow.collect { action ->
        log.debug { "Triggered Action: ${action.label}(${action.actionId})" }
        when (action.actionId) {
          GLOBAL_ACTION_DPAD_CENTER -> {
            clickFocused()
          }

          else -> {
            performGlobalAction(action.actionId)
          }
        }
      }
    }

    serviceClient =
      ConnectionServiceClient(this) { event ->
        globalInputHandler.post {
          try {
            when (event) {
              is MouseEvent -> {
                onMouseEvent(event)
              }

              is KeyboardEvent -> {
                onKeyboardEvent(event)
              }

              is ScreenEvent.SetClipboard -> {
                val data = event.data
                log.debug { "SetClipboard(variantCount=${data.variants.size})" }
                val knownFormats =
                  arrayOf(
                    ClipboardData.Format.Text // ClipboardData.Format.Bitmap
                  )

                for (format in knownFormats) {
                  val variant = data.variants[format] ?: continue

                  // TODO: Implement `Converter` concept
                  val clipData =
                    when (format) {
                      ClipboardData.Format.Text -> {
                        log.debug { "SetClipboard: Text(${variant.data.size})" }
                        val text = String(variant.data, Charsets.UTF_8)
                        ClipData.newPlainText("deskflow_clipboard", text)
                      }

                      else -> {
                        log.warn {
                          "SetClipboard: No converter for format $format"
                        }
                        continue
                      }
                    }

                  log.debug { "Clipboard variant ready: $variant" }
                  clipboard.setPrimaryClip(clipData)
                  break
                }
              }

              else -> {}
            }
          } catch (err: Exception) {
            log.error(err) {
              "Error running on globalInputHandler: ${err.message}"
            }
          }
        }
      }

    mousePointerView = View.inflate(baseContext, R.layout.mouse_pointer, null)
    mousePointerLayout =
      WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
          WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
          WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        PixelFormat.TRANSLUCENT,
      )

    mousePointerLayout.layoutInDisplayCutoutMode =
      LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
    mousePointerLayout.gravity = Gravity.TOP or Gravity.LEFT
    mousePointerLayout.x = 200
    mousePointerLayout.y = 200

    windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

    startService(Intent(applicationContext, ConnectionService::class.java))
    serviceClient.bind()
  }

  /**
   * Handle keyboard events from the client. This is where we process keyboard
   * events and pass them to the keyboard manager.
   * > Example: Used for handling key presses in the global input service.
   */
  private fun hidePointerOverlay() {
    if (!mousePointerVisible) return
    try {
      windowManager.removeView(mousePointerView)
    } catch (_: Exception) {}
    mousePointerVisible = false
    log.info { "pointer overlay hidden, native HID cursor takes over" }
  }

  /** Feed the event into the virtual USB mouse instead of synthesising touch gestures. */
  private fun forwardMouseToHid(event: MouseEvent) {
    if (mousePointerVisible) hidePointerOverlay()
    when (event.type) {
      MouseEvent.Type.Move -> {
        uhidX = event.x
        uhidY = event.y
        uhidBridge.moveTo(uhidX, uhidY)
      }
      MouseEvent.Type.MoveRelative -> {
        if (uhidX < 0 || uhidY < 0) {
          uhidX = mousePointerLayout.x
          uhidY = mousePointerLayout.y
        }
        val screen = getScreenSize()
        uhidX = (uhidX + event.x).coerceIn(0, screen.px.width - 1)
        uhidY = (uhidY + event.y).coerceIn(0, screen.px.height - 1)
        uhidBridge.moveTo(uhidX, uhidY)
      }
      MouseEvent.Type.Down -> uhidBridge.button(1, true)
      MouseEvent.Type.Up -> uhidBridge.button(1, false)
      MouseEvent.Type.Wheel -> {
        if (event.y != 0) uhidBridge.wheel(event.y)
        // Deskflow carries the tilt wheel in the x component of the wheel message.
        if (event.x != 0) uhidBridge.tilt(event.x)
      }
    }
  }

  /** Feed the event into the virtual USB keyboard. */
  private fun forwardKeyboardToHid(event: KeyboardEvent) {
    val keysym = event.id.toInt()
    val usage = UhidKeyMap.usageFor(keysym)
    if (keyEventCount <= 60) {
      log.warn {
        "hid key #$keyEventCount keysym=0x${keysym.toString(16)} usage=$usage " +
          "type=${event.type} mask=${event.mask}"
      }
    }
    uhidBridge.modifiers(UhidKeyMap.modifiersOf(event))
    if (usage == null) {
      if (keyEventCount <= 40) log.warn { "no HID usage for keysym 0x${keysym.toString(16)}" }
      return
    }
    when (event.type) {
      KeyboardEvent.Type.Down -> uhidBridge.key(usage, true)
      KeyboardEvent.Type.Up -> uhidBridge.key(usage, false)
      KeyboardEvent.Type.Repeat -> {
        uhidBridge.key(usage, false)
        uhidBridge.key(usage, true)
      }
    }
  }

  /**
   * Ctrl+Space (or Alt+Space) switches between the Deskflow virtual keyboard and the previous
   * IME, so Chinese/English input on the tablet itself stays reachable.
   */
  private fun isImeToggleShortcut(event: KeyboardEvent): Boolean {
    if (event.type != KeyboardEvent.Type.Down) return false
    val id = event.id.toInt()
    val isSpace = id == 0x20 || id == 0xFF20
    if (!isSpace) return false
    val mods = event.getModifiers()
    return mods.isControl || mods.isAlt
  }

  private fun toggleInputMethod() {
    val ids = imeManager.enabledInputMethodList.map { it.id }
    if (ids.size < 2) {
      log.warn { "IME toggle requested but only ${ids.size} IME(s) enabled" }
      return
    }
    val current = currentImeInfo?.id
    val next = ids.firstOrNull { it != current } ?: return
    val ok = softKeyboardController.switchToInputMethod(next)
    log.info { "IME toggle: current=$current next=$next ok=$ok" }
  }

  private fun onKeyboardEvent(event: KeyboardEvent) {
    keyEventCount += 1
    if (uhidBridge.isConnected) {
      forwardKeyboardToHid(event)
      return
    }
    if (isImeToggleShortcut(event)) {
      toggleInputMethod()
      return
    }
    if (keyEventCount <= 5 || keyEventCount % 25 == 0) {
      log.info {
        "key #$keyEventCount ${event.type} id=${event.id} mask=${event.mask} " +
          "ime=${currentImeInfo?.id} deskflowImeActive=${isDeskflowKeyboardActive()}"
      }
    }
    keyboardManager.process(event)
  }

  /**
   * Called when the service is destroyed. This is where we clean up resources
   * and remove the mouse pointer view.
   */
  override fun onDestroy() {
    serviceScope.cancel()
    serviceClient.unbind()
    try {
      if (mousePointerVisible) {
        windowManager.removeView(mousePointerView)
        mousePointerVisible = false
      }
    } catch (err: Exception) {
      log.warn(err) { "Unable to remove mouse pointer view" }
    }
    uhidBridge.stop()
    log.info { "service destroyed (mouse events received=$mouseEventCount)" }
    super.onDestroy()
  }

  /**
   * Perform a click on the closest node to the mouse pointer. This is used to
   * simulate a mouse click on the screen.
   * > Example: Used for clicking on buttons or input fields in the global input
   * > service.
   */
  @Suppress("unused")
  private fun clickClosestNodeToPointer() {
    val nodeInfo = rootInActiveWindow ?: return
    val nearestNodeToMouse: AccessibilityNodeInfo? =
      findSmallestNodeAtPoint(
        nodeInfo,
        mousePointerLayout.x,
        mousePointerLayout.y,
      )
    if (nearestNodeToMouse != null) {
      logNodeHierarchy(nearestNodeToMouse, 0)
      nearestNodeToMouse.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }
  }

  /**
   * Perform a click gesture at the current mouse pointer position. This is used
   * to simulate a mouse click on the screen.
   * > Example: Used for clicking on buttons or input fields in the global input
   * > service.
   */
  private fun clickGesture(
    x: Float = mousePointerLayout.x.toFloat(),
    y: Float = mousePointerLayout.y.toFloat(),
  ) {

    val path = Path().apply { moveTo(x, y) }
    val gesture =
      GestureDescription.Builder()
        .addStroke(StrokeDescription(path, 0, 100))
        .build()
    lastGestureAt = android.os.SystemClock.uptimeMillis()
    lastGestureLabel = "tap[$x,$y]"
    val accepted = dispatchGesture(gesture, gestureResultCallback, globalInputHandler)
    log.info {
      "gesture dispatch $lastGestureLabel accepted=$accepted (globalInputPending=$globalInputPending)"
    }
    if (!accepted) {
      log.warn { "dispatchGesture rejected the tap gesture" }
    }
  }

  /**
   * Keep the finger down on one spot for [heldMs]. Android turns a stationary touch that lasts
   * longer than the long-press timeout into a long press by itself, so there is no need to fake
   * the menu - we only have to keep the touch alive for as long as the button was held.
   */
  private fun dispatchHold(x: Float, y: Float, heldMs: Long) {
    val duration = heldMs.coerceIn(LONG_PRESS_MS, 2500L)
    val path = Path().apply { moveTo(x, y) }
    val gesture =
      GestureDescription.Builder()
        .addStroke(StrokeDescription(path, 0, duration))
        .build()

    lastGestureAt = android.os.SystemClock.uptimeMillis()
    lastGestureLabel = "hold[$x,$y,${duration}ms]"
    val accepted = dispatchGesture(gesture, gestureResultCallback, globalInputHandler)
    log.info { "gesture dispatch $lastGestureLabel accepted=$accepted" }
    if (!accepted) {
      log.warn { "dispatchGesture rejected the hold gesture" }
    }
  }

  private fun clampPoint(x: Float, y: Float): PointF {
    val screenSize = getScreenSize()
    val maxX = screenSize.px.width.toFloat() - 1f
    val maxY = screenSize.px.height.toFloat() - 1f
    return PointF(x.coerceIn(0f, maxX), y.coerceIn(0f, maxY))
  }

  /** Sample the path while the button is held so it can be replayed on release. */
  private fun recordDragPoint() {
    if (!dragActive) return

    val point = clampPoint(mousePointerLayout.x.toFloat(), mousePointerLayout.y.toFloat())
    val last = dragPoints.lastOrNull()
    if (last != null &&
      kotlin.math.hypot(
        (point.x - last.x).toDouble(),
        (point.y - last.y).toDouble(),
      ) < 4.0
    ) {
      return
    }

    if (dragFirstMoveAt == 0L) dragFirstMoveAt = android.os.SystemClock.uptimeMillis()
    dragPoints.add(point)
    if (dragPoints.size > 500) dragPoints.removeAt(0)
  }

  /**
   * Replay the recorded path as a single touch stroke. A short press without movement is a tap, a
   * press that was held before moving gets a stationary lead-in so Android treats it as a real
   * long-press drag (icon reordering, text selection) rather than a plain swipe.
   */
  private fun finishDrag() {
    if (!dragActive) return
    dragActive = false

    val end = clampPoint(mousePointerLayout.x.toFloat(), mousePointerLayout.y.toFloat())
    val dx = end.x - dragStartX
    val dy = end.y - dragStartY
    val moved = kotlin.math.hypot(dx.toDouble(), dy.toDouble())
    val heldBeforeMove =
      dragFirstMoveAt > 0L && dragFirstMoveAt - dragDownAt > 250L

    val heldMs = android.os.SystemClock.uptimeMillis() - dragDownAt

    if (moved < 12.0 || dragPoints.size < 2) {
      // A press that did not move is either a tap or a long press - decide by how long the
      // button was held, which is what Android itself uses.
      if (heldMs >= LONG_PRESS_MS) {
        log.info { "Drag ended as long press (held=${heldMs}ms at [$dragStartX,$dragStartY])" }
        dispatchHold(dragStartX, dragStartY, heldMs)
      } else {
        log.info { "Drag ended as tap (moved=$moved, held=${heldMs}ms)" }
        clickGesture()
      }
      dragPoints.clear()
      return
    }

    val path = Path()
    val start = dragPoints.first()
    path.moveTo(start.x, start.y)
    if (heldBeforeMove) {
      // Repeat the start point so the first part of the stroke time is spent holding still.
      repeat(24) { path.lineTo(start.x, start.y) }
    }
    for (index in 1 until dragPoints.size) {
      path.lineTo(dragPoints[index].x, dragPoints[index].y)
    }
    path.lineTo(end.x, end.y)

    val duration = (150L + dragPoints.size * 6L).coerceIn(220L, 1400L)
    lastGestureAt = android.os.SystemClock.uptimeMillis()
    lastGestureLabel =
      "drag(points=${dragPoints.size},hold=$heldBeforeMove,${duration}ms," +
        "[$dragStartX,$dragStartY]->[${end.x},${end.y}])"

    val gesture =
      GestureDescription.Builder()
        .addStroke(StrokeDescription(path, 0, duration))
        .build()
    val accepted = dispatchGesture(gesture, gestureResultCallback, globalInputHandler)
    log.info {
      "gesture dispatch $lastGestureLabel accepted=$accepted " +
        "dist=${kotlin.math.round(moved)}px"
    }
    if (!accepted) {
      log.warn { "dispatchGesture rejected the drag stroke" }
    }
    dragPoints.clear()
  }

  /**
   * Move the mouse pointer to the specified coordinates. This is used to update
   * the position of the mouse pointer on the screen.
   * > Example: Used for mouse movement in the global input service.
   */
  private fun moveMousePointer(x: Int, y: Int) {
    if (!mousePointerVisible) {
      if (logWarnedNoOverlay.compareAndSet(false, true)) {
        log.warn { "Pointer overlay not visible, mouse moves are ignored" }
      }
      return
    }

    val screenSize = getScreenSize()
    // Deskflow can report positions slightly outside the panel; with FLAG_LAYOUT_NO_LIMITS the
    // overlay would then be drawn off-screen and the cursor would seem to vanish.
    val clampedX = x.coerceIn(0, screenSize.px.width - 1)
    val clampedY = y.coerceIn(0, screenSize.px.height - 1)
    log.debug {
      "Cursor move to [$clampedX, $clampedY] with size(${screenSize.px.width},${screenSize.px.height})"
    }
    mousePointerLayout.x = clampedX
    mousePointerLayout.y = clampedY

    try {
      if (!mousePointerView.isAttachedToWindow) {
        windowManager.addView(mousePointerView, mousePointerLayout)
      } else {
        windowManager.updateViewLayout(mousePointerView, mousePointerLayout)
      }
    } catch (err: Exception) {
      log.warn(err) { "Unable to update mouse pointer view" }
    }
  }

  /**
   * Move the cursor to the specified coordinates. This is used to move the
   * mouse pointer to a specific location on the screen.
   * > Example: Used for mouse movement in the global input service.
   */
  private fun onMouseEvent(event: MouseEvent) {
    mouseEventCount += 1
    if (uhidBridge.isConnected) {
      forwardMouseToHid(event)
      return
    }

    // The bridge may have gone away after we hid the overlay for HID mode. Without this the
    // accessibility fallback would silently drop every move, because moveMousePointer() bails out
    // while mousePointerVisible is false.
    if (!mousePointerVisible) {
      log.warn { "UHID bridge is gone, restoring the overlay pointer" }
      setupMousePointer()
    }
    when (event.type) {
      MouseEvent.Type.Move,
      MouseEvent.Type.MoveRelative -> {
        if (mouseEventCount == 1 || mouseEventCount % 50 == 0) {
          log.info {
            "mouse #$mouseEventCount ${event.type} raw=[${event.x},${event.y}] " +
              "pointer=[${mousePointerLayout.x},${mousePointerLayout.y}] " +
              "overlay=$mousePointerVisible drag=$dragActive points=${dragPoints.size}"
          }
        }
      }
      else -> {
        log.info {
          "mouse #$mouseEventCount ${event.type} raw=[${event.x},${event.y}] " +
            "pointer=[${mousePointerLayout.x},${mousePointerLayout.y}] " +
            "overlay=$mousePointerVisible drag=$dragActive points=${dragPoints.size}"
        }
      }
    }
    when (event.type) {
      MouseEvent.Type.Move -> {
        moveMousePointer(event.x, event.y)
        recordDragPoint()
      }

      MouseEvent.Type.MoveRelative -> {
        moveMousePointer(
          mousePointerLayout.x + event.x,
          mousePointerLayout.y + event.y,
        )
        recordDragPoint()
      }

      MouseEvent.Type.Down -> {
        log.info { "Down at [${mousePointerLayout.x}, ${mousePointerLayout.y}]" }
        dragActive = true
        dragDownAt = android.os.SystemClock.uptimeMillis()
        dragFirstMoveAt = 0L
        dragStartX = mousePointerLayout.x.toFloat()
        dragStartY = mousePointerLayout.y.toFloat()
        dragPoints.clear()
        dragPoints.add(PointF(dragStartX, dragStartY))
      }

      MouseEvent.Type.Up -> {
        log.info { "Up at [${mousePointerLayout.x}, ${mousePointerLayout.y}]" }
        finishDrag()
      }

      MouseEvent.Type.Wheel -> {
        // Deskflow reports one wheel notch as 120 units (WHEEL_DELTA). The old code dropped
        // anything below 240, which silently discarded every single-notch scroll.
        wheelAccumulator += event.y
        val notches = wheelAccumulator / WHEEL_DELTA
        if (notches == 0) return
        wheelAccumulator -= notches * WHEEL_DELTA
        log.info { "wheel y=${event.y} notches=$notches rest=$wheelAccumulator" }
        scrollBy(notches)
      }
    }
  }

  /** Set up the pointer view and add it to the window manager. */
  private fun setupMousePointer() {
    when (canDrawOverlays()) {
      true -> {
        if (!mousePointerVisible) {
          windowManager.addView(mousePointerView, mousePointerLayout)
          mousePointerVisible = true
        }
      }

      false -> {
        log.warn { "Overlay permissions not granted yet" }
      }
    }
  }

  /**
   * Called when the service is started. This is where we set the service to be
   * sticky and return START_STICKY.
   */
  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    return START_STICKY
  }

  val deskflowImeInfo: InputMethodInfo?
    get() =
      imeManager.inputMethodList.find {
        it.packageName.lowercase().contains("deskflow")
      }

  val isDeskflowImeEnabled: Boolean
    get() =
      imeManager.enabledInputMethodList.any { it.id == deskflowImeInfo?.id }

  private val onClipboardChanged =
    object : ClipboardManager.OnPrimaryClipChangedListener {
      override fun onPrimaryClipChanged() {
        catch({
          val clip = clipboard.primaryClip

          log.debug { "onPrimaryClipChanged(clip=$clip)" }
          if (clip == null) return@catch
          val clipDesc = clip.description
          val itemIdx =
            0.rangeUntil(clipDesc.mimeTypeCount).find { idx ->
              listOf(
                  ClipDescription.MIMETYPE_TEXT_PLAIN,
                  ClipDescription.MIMETYPE_TEXT_HTML,
                )
                .contains(clipDesc.getMimeType(idx))
            }

          if (itemIdx == null) {
            log.warn { "No compatible mimetypes in primary clip" }
            return@catch
          }
          val item = clip.getItemAt(itemIdx)
          val text = item.coerceToText(this@GlobalInputService).toString()
          if (text.isBlank()) {
            log.warn { "ignoring empty clipdata \"${text}\"" }
            return@catch
          }
          val clipboardData =
            ClipboardData(
              0,
              0,
              mapOf(
                ClipboardData.Format.Text to
                  ClipboardData.Variant(
                    ClipboardData.Format.Text,
                    text.toByteArray(),
                  )
              ),
            )
          serviceClient.setClipboardData(
            Bundle().apply { putSerializable("clipboardData", clipboardData) }
          )
        }) { err: Throwable ->
          log.error(err) { "unable to update clipboard" }
        }
      }
    }

  /**
   * Called when the service is connected to the system. This is where we set up
   * the cursor and fetch the home packages.
   */
  override fun onServiceConnected() {
    super.onServiceConnected()
    try {
      onServiceConnectedInternal()
    } catch (err: Throwable) {
      log.error(err) { "onServiceConnected failed: ${err.message}" }
    }
  }

  private fun onServiceConnectedInternal() {
    val imeId = deskflowImeInfo
    Log.i(TAG, "imeId=$imeId,imeEnabled=$isDeskflowImeEnabled")
    clipboard.addPrimaryClipChangedListener(this.onClipboardChanged)

    setupMousePointer()

    sendServiceConnectionEvent<GlobalInputService>()

    fetchHomePackages()
    val pkgName = rootInActiveWindow?.packageName
    isHomeScreenActiveFlow.value =
      pkgName == null || knownHomePackages.contains(pkgName)

    val size = getScreenSize()
    log.info {
      "service ready: sdk=${android.os.Build.VERSION.SDK_INT} " +
        "screen=${size.px.width}x${size.px.height} density=${resources.displayMetrics.density} " +
        "overlay=$mousePointerVisible ime=${deskflowImeInfo?.id} imeEnabled=$isDeskflowImeEnabled " +
        "currentIme=${currentImeInfo?.id} canDrawOverlays=${canDrawOverlays()}"
    }
  }

  /**
   * All accessibility events are received here; we pay little attention to
   * them, but we do check for window state changes to determine if the home
   * screen is active.
   */
  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    // Never let a framework/API mismatch take the whole service down: losing this process also
    // loses the mouse pointer overlay and the active connection.
    try {
      log.debug { "onAccessibilityEvent: ${event?.eventType}" }
      when (event?.eventType) {
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
          checkIMESetup()
        }
        AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
          val pkgName = rootInActiveWindow?.packageName
          isHomeScreenActiveFlow.value =
            pkgName == null || knownHomePackages.contains(pkgName)
        }
        else -> {
          log.debug { "Ignored event: ${event?.eventType}" }
        }
      }
    } catch (err: Throwable) {
      log.error(err) { "onAccessibilityEvent failed: ${err.message}" }
    }
  }

  override fun onInterrupt() {
    // Required override.
  }

  /**
   * Perform a swipe gesture. If [up] is true, it swipes up, otherwise it swipes
   * down. The swipe starts from the middle of the screen and goes to the top or
   * bottom.
   * > Example: Used for scrolling in lists or returning to the home screen.
   */
  /**
   * Walk up from the node under the pointer until a scrollable container is found and ask it to
   * scroll. Returns true when the action was accepted.
   */
  private fun scrollNodeAtPointer(notches: Int): Boolean {
    val root = rootInActiveWindow ?: return false
    var node: AccessibilityNodeInfo? =
      try {
        findSmallestNodeAtPoint(root, mousePointerLayout.x, mousePointerLayout.y)
      } catch (err: Exception) {
        log.warn(err) { "findSmallestNodeAtPoint failed" }
        null
      } ?: return false

    val forward = notches < 0
    val action =
      if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
      else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
    val steps = abs(notches).coerceIn(1, 8)

    try {
      while (node != null) {
        val current = node
        if (current.isScrollable) {
          var accepted = false
          repeat(steps) {
            if (current.performAction(action)) accepted = true
          }
          log.info {
            "wheel node scroll forward=$forward steps=$steps accepted=$accepted " +
              "node=${current.className}"
          }
          return accepted
        }
        node = current.parent
      }
    } catch (err: Exception) {
      log.warn(err) { "scrollNodeAtPointer failed" }
    }
    log.info { "wheel fallback to gesture (no scrollable node) notches=$notches" }
    return false
  }

  private fun scrollBy(notches: Int) {
    if (notches == 0) return

    // Preferred path: ask the scrollable node under the pointer to scroll. This does not depend on
    // synthetic gesture synthesis at all, so it is reliable on this HarmonyOS build and it cannot
    // be confused with a navigation gesture.
    if (scrollNodeAtPointer(notches)) return

    if (globalInputPending) {
      // A scroll gesture is still running; keep the accumulated notches for the next event.
      wheelAccumulator += notches * WHEEL_DELTA
      return
    }

    val screen = getScreenSize()
    val width = screen.px.width.toFloat()
    val height = screen.px.height.toFloat()

    val pointerX = mousePointerLayout.x.toFloat().coerceIn(1f, width - 1f)
    // About one notch worth of content per wheel step.
    val perNotch = height * 0.16f
    val distance = (perNotch * abs(notches)).coerceAtMost(height * 0.6f)

    // Wheel up (positive notch) means "show earlier content", which is a downward finger drag.
    val fingerUp = notches < 0
    var startY = mousePointerLayout.y.toFloat().coerceIn(1f, height - 1f)
    var endY = if (fingerUp) startY - distance else startY + distance

    if (fingerUp && endY < 1f) {
      startY = height * 0.75f
      endY = startY - distance
    } else if (!fingerUp && endY > height - 1f) {
      startY = height * 0.25f
      endY = startY + distance
    }

    // Keep the stroke away from the system gesture zones: a downward swipe that starts near the
    // top edge opens the notification shade instead of scrolling, and an upward swipe that starts
    // near the bottom edge triggers the navigation gesture.
    if (!fingerUp && startY < height * 0.15f) {
      startY = height * 0.45f
      endY = startY + distance
    } else if (fingerUp && startY > height * 0.9f) {
      startY = height * 0.55f
      endY = startY - distance
    }

    val path =
      Path().apply {
        moveTo(pointerX, startY)
        lineTo(pointerX, endY)
      }

    val duration = (90L * abs(notches)).coerceIn(90L, 320L)
    lastGestureAt = android.os.SystemClock.uptimeMillis()
    lastGestureLabel =
      "scroll(notches=$notches,fingerUp=$fingerUp,${duration}ms,[$startY->$endY])"

    val gesture =
      GestureDescription.Builder()
        .addStroke(StrokeDescription(path, 0, duration))
        .build()

    globalInputPending = true
    val accepted = dispatchGesture(gesture, gestureResultCallback, globalInputHandler)
    log.info { "gesture dispatch $lastGestureLabel accepted=$accepted" }
    if (!accepted) {
      globalInputPending = false
      log.warn { "dispatchGesture rejected the scroll gesture" }
    } else {
      // Safety net: some builds never deliver the gesture callback, which used to leave
      // globalInputPending stuck at true and killed every later scroll.
      globalInputHandler.postDelayed(
        { globalInputPending = false },
        duration + 150L,
      )
    }
  }

  /**
   * Fetch the list of known home packages. This is used to determine if the
   * current screen is the home screen.
   */
  private fun fetchHomePackages() {
    val intent =
      Intent(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_HOME) }
    val resolveInfoList =
      packageManager.queryIntentActivities(
        intent,
        PackageManager.MATCH_DEFAULT_ONLY,
      )
    knownHomePackages.clear()
    for (info in resolveInfoList) {
      knownHomePackages.add(info.activityInfo.packageName)
    }
  }

  /**
   * Click the currently focused node. This is useful for clicking on input
   * fields or buttons that are currently focused.
   * > Example: It's used for the DPAD_CENTER action in the system actions.
   */
  private fun clickFocused() {
    val focusedNode = findFocus(FOCUS_INPUT)
    // val focusedNode =
    // rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
    if (focusedNode != null) {
      logNodeHierarchy(focusedNode, 0)
      focusedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    } else {
      log.warn { "No focused node found to click" }
    }
  }

  /// **
  // * Example: continuously move pointer in a circle.
  // * Call this from onServiceConnected or via a button in your overlay.
  // */
  // fun spinPointer(centerX: Int, centerY: Int, radius: Int, steps: Int = 36,
  // intervalMs: Long = 100) {
  //    for (i in 0 until steps) {
  //        uiHandler.postDelayed({
  //            val theta = 2 * Math.PI * i / steps
  //            val x = centerX + (radius * Math.cos(theta)).toInt()
  //            val y = centerY + (radius * Math.sin(theta)).toInt()
  //            movePointer(centerX, centerY, x - centerX, y - centerY)
  //        }, i * intervalMs)
  //    }
  // }

  companion object {
    private const val CHANNEL_ID = "deskflow_service_channel"
    private const val NOTIF_IME_NOT_SETUP_ID = 1

    /** 一个鼠标滚轮刻度，Synergy/Deskflow 协议固定用 120。 */
    private const val WHEEL_DELTA = 120

    /** Android 的长按判定阈值，与 ViewConfiguration.getLongPressTimeout() 默认值一致。 */
    private const val LONG_PRESS_MS = 500L

    private val TAG = GlobalInputService::class.java.simpleName
    private val log =
      KLoggingManager.logger(GlobalInputService::class.java.simpleName)

    private fun logNodeHierarchy(nodeInfo: AccessibilityNodeInfo, depth: Int) {
      val bounds = Rect()
      nodeInfo.getBoundsInScreen(bounds)

      val sb = StringBuilder()
      if (depth > 0) {
        (0..<depth).forEach { _ -> sb.append("  ") }
        sb.append("\u2514 ")
      }
      sb.append(nodeInfo.className)
      sb.append(" (" + nodeInfo.childCount + ")")
      sb.append(" $bounds")
      if (nodeInfo.getText() != null) {
        sb.append(" - \"" + nodeInfo.getText() + "\"")
      }
      log.trace { sb.toString() }

      for (i in 0..<nodeInfo.childCount) {
        val childNode = nodeInfo.getChild(i)
        if (childNode != null) {
          logNodeHierarchy(childNode, depth + 1)
        }
      }
    }

    private fun findSmallestNodeAtPoint(
      sourceNode: AccessibilityNodeInfo,
      x: Int,
      y: Int,
    ): AccessibilityNodeInfo? {
      val bounds = Rect()
      sourceNode.getBoundsInScreen(bounds)

      if (!bounds.contains(x, y)) {
        return null
      }

      for (i in 0..<sourceNode.childCount) {
        val nearestSmaller =
          findSmallestNodeAtPoint(sourceNode.getChild(i), x, y)
        if (nearestSmaller != null) {
          return nearestSmaller
        }
      }
      return sourceNode
    }
  }
}
