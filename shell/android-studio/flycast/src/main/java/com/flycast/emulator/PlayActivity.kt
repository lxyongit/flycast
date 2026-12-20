package com.flycast.emulator

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.flycast.emulator.emu.JNIdc
import com.flycast.emulator.emu.NativeGLView
import com.flycast.emulator.emu.VGamepad
import com.flycast.emulator.periph.InputDeviceManager
import com.swordfish.touchinput.radial.LemuroidPadTheme
import com.swordfish.touchinput.radial.LocalLemuroidPadTheme
import com.swordfish.touchinput.radial.layouts.DreamcastLeft
import com.swordfish.touchinput.radial.layouts.DreamcastRight
import com.swordfish.touchinput.radial.layouts.shared.ComposeTouchLayouts
import com.swordfish.touchinput.radial.settings.TouchControllerSettingsManager
import gg.padkit.PadKit
import gg.padkit.inputevents.InputEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText

class PlayActivity : BaseGLActivity() {

    private companion object {
        const val TEXT_INPUT_HEIGHT_PADDING = 15
    }

    private var mView: NativeGLView? = null
    internal var mTextEdit: View? = null
    private var mScreenKeyboardShown = false
    private var initialCheatsPath: String? = null
    private var initialCheatsApplied = false
    @Volatile
    private var activityInForeground = false

    // vgamepad::ControlId values
    private object ControlId {
        const val LEFT = 0
        const val UP = 1
        const val RIGHT = 2
        const val DOWN = 3
        const val X = 4
        const val Y = 5
        const val B = 6
        const val A = 7
        const val START = 8
        const val LEFT_TRIGGER = 9
        const val RIGHT_TRIGGER = 10
        const val LEFT_UP = 20
        const val RIGHT_UP = 21
        const val LEFT_DOWN = 22
        const val RIGHT_DOWN = 23
    }

    /** Maps Android KeyEvent keycodes to flycast vgamepad::ControlId values */
    private val keycodeToControlId = mapOf(
        KeyEvent.KEYCODE_BUTTON_A to ControlId.A,
        KeyEvent.KEYCODE_BUTTON_B to ControlId.B,
        KeyEvent.KEYCODE_BUTTON_X to ControlId.X,
        KeyEvent.KEYCODE_BUTTON_Y to ControlId.Y,
        KeyEvent.KEYCODE_BUTTON_START to ControlId.START,
    )

    /** Suppress native vgamepad overlay; game-mode touch is handled entirely by Compose. */
    private class PlayGLView(context: Context) : NativeGLView(context) {
        override fun showVGamepad() {
            VGamepad.hide()
        }

        override fun setVGamepadEditMode(editing: Boolean) {
            VGamepad.hide()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            // When native ImGui overlay is open, forward for mouse navigation
            if (JNIdc.guiIsOpen()) return super.onTouchEvent(event)
            // Handle real mouse/stylus input directly
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
                InputDeviceManager.getInstance().mouseEvent(
                    Math.round(event.x), Math.round(event.y), event.buttonState
                )
                return true
            }
            // Game mode: skip VirtualJoystickDelegate so VGamepad.show() is never called
            return false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val launchIntent = intent
        recordDirectLaunchContext(launchIntent)
        initialCheatsPath = launchIntent?.getStringExtra("cheatsPath")
        super.onCreate(savedInstanceState)
        if (isFinishing) return
        VGamepad.hide()

        setContent {
            val settings = remember { TouchControllerSettingsManager.Settings() }
            var guiOpen by remember { mutableStateOf(false) }
            var physicalGamepadConnected by remember {
                mutableStateOf(InputDeviceManager.getInstance().hasPhysicalGamepad())
            }
            LaunchedEffect(Unit) {
                while (isActive) {
                    guiOpen = JNIdc.guiIsOpen()
                    physicalGamepadConnected = InputDeviceManager.getInstance().hasPhysicalGamepad()
                    delay(100)
                }
            }
            LaunchedEffect(guiOpen, physicalGamepadConnected) {
                VGamepad.hide()
                if (guiOpen || physicalGamepadConnected) {
                    InputDeviceManager.getInstance().virtualReleaseAll()
                }
            }

            CompositionLocalProvider(
                LocalLemuroidPadTheme provides LemuroidPadTheme(),
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    PadKit(
                        modifier = Modifier.fillMaxSize(),
                        onInputEvents = { events -> handlePadKitEvents(events) },
                    ) {
                        // Game rendering surface
                        AndroidView(
                            modifier = Modifier.fillMaxSize(),
                            factory = { ctx -> PlayGLView(ctx).also { mView = it } },
                        )

                        if (!guiOpen && physicalGamepadConnected) {
                            MenuOverlayButton(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .padding(end = 16.dp, top = 16.dp),
                                onClick = { JNIdc.guiOpenSettings() },
                            )
                        }

                        if (!guiOpen && !physicalGamepadConnected) {
                            Box(modifier = Modifier.fillMaxSize()) {
                                DreamcastLeft(
                                    modifier = Modifier.align(Alignment.BottomStart),
                                    settings = settings,
                                )
                                DreamcastRight(
                                    modifier = Modifier.align(Alignment.BottomEnd),
                                    settings = settings,
                                )

                                Row(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(end = 16.dp, top = 16.dp),
                                ) {
                                    AnalogTriggerButton(
                                        label = "LT",
                                        controlId = ControlId.LEFT_TRIGGER,
                                    )
                                    AnalogTriggerButton(
                                        label = "RT",
                                        controlId = ControlId.RIGHT_TRIGGER,
                                        modifier = Modifier.padding(start = 8.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        recordDirectLaunchContext(intent)
    }

    private fun recordDirectLaunchContext(launchIntent: Intent?) {
        if (launchIntent == null ||
            launchIntent.getBooleanExtra(LaunchActivity.EXTRA_FORWARDED_BY_LAUNCH, false)
        ) {
            return
        }
        CrashLogReporter.updateLaunchContext(
            launchIntent,
            referrer?.toString(),
            callingPackage,
        )
    }

    override fun doPause() {
        mView?.pause()
    }

    override fun doResume() {
        mView?.resume()
    }

    override fun onResume() {
        activityInForeground = true
        super.onResume()
        VGamepad.hide()
    }

    override fun onGameStateChange(started: Boolean) {
        super.onGameStateChange(started)
        Log.d("flycast", "Game state changed: started=$started, initialCheatsPath=$initialCheatsPath")
        if (started && !initialCheatsApplied) {
            val cheatsPath = initialCheatsPath
            if (!cheatsPath.isNullOrBlank()) {
                initialCheatsApplied = true
                try {
                    JNIdc.applyRetroAppCheats(cheatsPath)
                } catch (e: Exception) {
                    Log.e("flycast", "Failed to import RetroApp cheats", e)
                    CrashLogReporter.reportError(
                        "cheat_import_error",
                        "Failed to import RetroApp cheats",
                        e,
                    )
                }
            }
        }
        runOnUiThread {
            VGamepad.hide()
            if (!started && activityInForeground && JNIdc.guiIsContentBrowser() && !isFinishing) {
                finish()
            }
        }
    }

    override fun isSurfaceReady(): Boolean {
        return mView != null && mView!!.isSurfaceReady
    }

    private fun handlePadKitEvents(events: List<InputEvent>) {
        events.forEach { event ->
            when (event) {
                is InputEvent.Button -> {
                    if (event.id == KeyEvent.KEYCODE_BUTTON_MODE) {
                        if (event.pressed) JNIdc.guiOpenSettings()
                        return@forEach
                    }
                    val controlId = keycodeToControlId[event.id] ?: return@forEach
                    InputDeviceManager.getInstance()
                        .virtualButtonInput(controlId, event.pressed)
                }

                is InputEvent.DiscreteDirection -> {
                    if (event.id == ComposeTouchLayouts.MOTION_SOURCE_DPAD) {
                        handleDpadDirection(event.direction)
                    }
                }

                is InputEvent.ContinuousDirection -> {
                    if (event.id == ComposeTouchLayouts.MOTION_SOURCE_LEFT_STICK) {
                        val x = if (!event.direction.x.isNaN()) event.direction.x else 0f
                        val y = if (!event.direction.y.isNaN()) -event.direction.y else 0f
                        InputDeviceManager.getInstance().virtualJoystick(x, y)
                    }
                }
            }
        }
    }

    /**
     * Converts a PadKit D-pad direction Offset to flycast button presses.
     *
     * PadKit's DiscreteDirection uses a rotated coordinate system. After applying
     * y-negation (following Lemuroid's convention), the mapping is:
     *   (x > 0, y = 0)  → Right
     *   (x < 0, y = 0)  → Left
     *   (x = 0, y > 0)  → Down
     *   (x = 0, y < 0)  → Up
     *   diagonals        → combined (LeftUp, RightUp, LeftDown, RightDown)
     *   Offset.Zero      → center (release all)
     *   Offset.Unspecified → finger lifted (release all)
     */
    private fun handleDpadDirection(direction: Offset) {
        // Release all d-pad buttons before applying new state
        releaseDpadButtons()

        if (direction.x.isNaN() || direction == Offset.Zero) return

        val xVal = direction.x
        val yVal = -direction.y   // negate y following Lemuroid convention

        val pressingLeft = xVal < -0.1f
        val pressingRight = xVal > 0.1f
        val pressingUp = yVal < -0.1f
        val pressingDown = yVal > 0.1f

        val input = InputDeviceManager.getInstance()

        if (pressingLeft && pressingUp) {
            input.virtualButtonInput(ControlId.LEFT_UP, true)
        } else if (pressingRight && pressingUp) {
            input.virtualButtonInput(ControlId.RIGHT_UP, true)
        } else if (pressingLeft && pressingDown) {
            input.virtualButtonInput(ControlId.LEFT_DOWN, true)
        } else if (pressingRight && pressingDown) {
            input.virtualButtonInput(ControlId.RIGHT_DOWN, true)
        } else if (pressingLeft) {
            input.virtualButtonInput(ControlId.LEFT, true)
        } else if (pressingRight) {
            input.virtualButtonInput(ControlId.RIGHT, true)
        } else if (pressingUp) {
            input.virtualButtonInput(ControlId.UP, true)
        } else if (pressingDown) {
            input.virtualButtonInput(ControlId.DOWN, true)
        }
    }

    private fun releaseDpadButtons() {
        val input = InputDeviceManager.getInstance()
        input.virtualButtonInput(ControlId.LEFT, false)
        input.virtualButtonInput(ControlId.RIGHT, false)
        input.virtualButtonInput(ControlId.UP, false)
        input.virtualButtonInput(ControlId.DOWN, false)
        input.virtualButtonInput(ControlId.LEFT_UP, false)
        input.virtualButtonInput(ControlId.RIGHT_UP, false)
        input.virtualButtonInput(ControlId.LEFT_DOWN, false)
        input.virtualButtonInput(ControlId.RIGHT_DOWN, false)
    }

    override fun onPause() {
        activityInForeground = false
        super.onPause()
        // Release all virtual inputs when pausing
        InputDeviceManager.getInstance().virtualReleaseAll()
    }

    private inner class ShowTextInputTask(
        private var x: Int,
        private var y: Int,
        private var w: Int,
        private var h: Int,
    ) : Runnable {
        init {
            if (w <= 0) {
                w = 1
            }
            if (h + TEXT_INPUT_HEIGHT_PADDING <= 0) {
                h = 1 - TEXT_INPUT_HEIGHT_PADDING
            }
        }

        override fun run() {
            val params = FrameLayout.LayoutParams(w, h + TEXT_INPUT_HEIGHT_PADDING).apply {
                leftMargin = x
                topMargin = y
            }
            if (mTextEdit == null) {
                mTextEdit = PlayDummyEdit(this@PlayActivity)
                addContentView(mTextEdit, params)
            } else {
                mTextEdit?.layoutParams = params
            }

            mTextEdit?.visibility = View.VISIBLE
            mTextEdit?.requestFocus()

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            mTextEdit?.let {
                imm.restartInput(it)
                imm.showSoftInput(it, 0)
            }

            mScreenKeyboardShown = true
            Log.d("flycast", "PlayActivity.ShowTextInputTask: run")
        }
    }

    private fun showTextInput(x: Int, y: Int, w: Int, h: Int) {
        handler.post(ShowTextInputTask(x, y, w, h))
    }

    internal fun hideTextInput() {
        val textEdit = mTextEdit ?: return
        textEdit.postDelayed({
            textEdit.layoutParams = FrameLayout.LayoutParams(0, 0)

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(textEdit.windowToken, 0)

            mScreenKeyboardShown = false
            mView?.requestFocus()
        }, 50)
    }

    // Called from native code via JNI (required by Java_com_flycast_emulator_BaseGLActivity_register)
    fun showScreenKeyboard(show: Boolean) {
        handler.post {
            if (!show && (mTextEdit == null || !mScreenKeyboardShown)) {
                return@post
            }

            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            if (show) {
                if (!mScreenKeyboardShown) {
                    showTextInput(0, 0, 16, 100)
                } else {
                    mTextEdit?.let {
                        it.requestFocus()
                        imm.restartInput(it)
                        imm.showSoftInput(it, 0)
                    }
                }
            } else {
                hideTextInput()
            }
        }
    }

    // Called from native code via JNI (required by Java_com_flycast_emulator_BaseGLActivity_register)
    fun setVGamepadEditMode(editing: Boolean) {
        // No-op: PlayActivity uses Lemuroid Compose touch controls, not NativeGLView vgamepad
    }
}

private class PlayDummyEdit(
    context: Context,
) : View(context), View.OnKeyListener {
    private val activity = context as PlayActivity
    private var inputConnection: PlayInputConnection? = null

    init {
        isFocusableInTouchMode = true
        isFocusable = true
        setOnKeyListener(this)
    }

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onKey(v: View?, keyCode: Int, event: KeyEvent): Boolean {
        val devManager = InputDeviceManager.getInstance()
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (!event.isCtrlPressed && (event.isPrintingKey || event.keyCode == KeyEvent.KEYCODE_SPACE)) {
                    inputConnection?.commitText(String(Character.toChars(event.unicodeChar)), 1)
                } else {
                    devManager.keyboardEvent(event.keyCode, true)
                }
                true
            }

            KeyEvent.ACTION_UP -> {
                devManager.keyboardEvent(event.keyCode, false)
                true
            }

            else -> false
        }
    }

    override fun onKeyPreIme(keyCode: Int, event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
            if (activity.mTextEdit != null && activity.mTextEdit?.visibility == View.VISIBLE) {
                val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                inputConnection?.sendKeyEvent(downEvent)
                val upEvent = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                inputConnection?.sendKeyEvent(upEvent)
            }
        }
        return super.onKeyPreIme(keyCode, event)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): BaseInputConnection {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or EditorInfo.IME_FLAG_NO_FULLSCREEN
        return PlayInputConnection(this).also { inputConnection = it }
    }

    private class PlayInputConnection(
        private val edit: PlayDummyEdit,
    ) : BaseInputConnection(edit, true) {
        override fun sendKeyEvent(event: KeyEvent): Boolean {
            if (event.keyCode == KeyEvent.KEYCODE_ENTER) {
                edit.activity.hideTextInput()
            }
            return super.sendKeyEvent(event)
        }

        override fun commitText(text: CharSequence, newCursorPosition: Int): Boolean {
            val devManager = InputDeviceManager.getInstance()
            var index = 0
            while (index < text.length) {
                val codePoint = Character.codePointAt(text, index)
                if (codePoint == '\n'.code) {
                    edit.activity.hideTextInput()
                    return true
                }
                devManager.keyboardText(codePoint)
                index += Character.charCount(codePoint)
            }
            return super.commitText(text, newCursorPosition)
        }

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            if (beforeLength > 0 && afterLength == 0) {
                Log.d("flycast", "deleteSurroundingText before=$beforeLength")
                val downEvent = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                val upEvent = KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL).apply {
                    source = InputDevice.SOURCE_KEYBOARD
                }
                var ret = true
                repeat(beforeLength) {
                    val retKey = sendKeyEvent(downEvent)
                    sendKeyEvent(upEvent)
                    ret = ret && retKey
                }
                return ret
            }
            return super.deleteSurroundingText(beforeLength, afterLength)
        }
    }
}

@Composable
private fun MenuOverlayButton(
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .height(44.dp)
            .width(44.dp)
            .clip(shape)
            .background(Color.Black.copy(alpha = 0.45f))
            .border(1.dp, Color.White.copy(alpha = 0.35f), shape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Image(
            painter = painterResource(id = R.drawable.button_menu),
            contentDescription = stringResource(R.string.game_menu),
            modifier = Modifier
                .width(22.dp)
                .height(22.dp),
            contentScale = ContentScale.Fit,
        )
    }
}

@Composable
private fun AnalogTriggerButton(
    label: String,
    controlId: Int,
    modifier: Modifier = Modifier,
) {
    var pressure by remember { mutableFloatStateOf(0f) }
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = modifier
            .width(52.dp)
            .height(88.dp)
            .clip(shape)
            .background(Color.White.copy(alpha = 0.15f))
            .border(1.dp, Color.White.copy(alpha = 0.35f), shape)
            .pointerInput(controlId) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    val h = size.height.toFloat()
                    pressure = (1f - down.position.y / h).coerceIn(0f, 1f)
                    InputDeviceManager.getInstance().virtualTrigger(controlId, pressure)
                    while (true) {
                        val ev = awaitPointerEvent()
                        val change = ev.changes.find { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) break
                        pressure = (1f - change.position.y / h).coerceIn(0f, 1f)
                        InputDeviceManager.getInstance().virtualTrigger(controlId, pressure)
                    }
                    pressure = 0f
                    InputDeviceManager.getInstance().virtualTrigger(controlId, 0f)
                }
            },
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .fillMaxHeight(pressure.coerceAtLeast(0.02f))
                .background(Color(0xFF29B6F6).copy(alpha = 0.75f)),
        )
        BasicText(
            text = label,
            style = TextStyle(
                color = Color.White,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            ),
            modifier = Modifier.align(Alignment.Center),
        )
    }
}
