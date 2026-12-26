package com.flycast.emulator;

import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.Display;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.RelativeLayout;

import androidx.annotation.Nullable;

import com.flycast.emulator.emu.JNIdc;
import com.flycast.emulator.emu.NativeGLView;
import com.flycast.emulator.periph.InputDeviceManager;

public final class NativeGLActivity extends BaseGLActivity {

    private ViewGroup mLayout;   // used for text input
    private NativeGLView mView;
    View mTextEdit;
    private boolean mScreenKeyboardShown;

    // XD Stage 3: VMU on the bottom (secondary) display
    private VmuPresentation mVmuPresentation;
    private DisplayManager.DisplayListener mDisplayListener;
    private boolean mOverlayWasEnabled;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        Log.i("flycast", "NativeGLActivity.onCreate");
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        super.onCreate(savedInstanceState);

        // Create the actual GL view
        mView = new NativeGLView(this);
        mLayout = new RelativeLayout(this);
        mLayout.addView(mView);

        setContentView(mLayout);

        // XD Stage 3: set up the VMU bottom-screen presentation, if any
        setupVmuPresentation();

        // XD VMU-3 Fix 12: standing in-app update check (Xue's rule —
        // every build, fail-silent; see UpdateChecker).
        UpdateChecker.checkForUpdate(this);

        Log.i("flycast", "NativeGLActivity.onCreate done");
    }

    // XD Stage 3: find a secondary display and show the VMU presentation on it.
    private void setupVmuPresentation() {
        final DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (dm == null)
            return;
        showVmuOnSecondaryDisplay(dm);
        mDisplayListener = new DisplayManager.DisplayListener() {
            @Override
            public void onDisplayAdded(int displayId) {
                showVmuOnSecondaryDisplay(dm);
            }

            @Override
            public void onDisplayRemoved(int displayId) {
                if (mVmuPresentation != null && mVmuPresentation.getDisplay() != null
                        && mVmuPresentation.getDisplay().getDisplayId() == displayId)
                    dismissVmuPresentation();
            }

            @Override
            public void onDisplayChanged(int displayId) {
            }
        };
        dm.registerDisplayListener(mDisplayListener, null);
    }

    private void showVmuOnSecondaryDisplay(DisplayManager dm) {
        if (mVmuPresentation != null)
            return;
        Display target = null;
        Display[] presentationDisplays = dm.getDisplays(DisplayManager.DISPLAY_CATEGORY_PRESENTATION);
        if (presentationDisplays.length > 0) {
            target = presentationDisplays[0];
        } else {
            // Fallback: any display that isn't the built-in default one
            for (Display display : dm.getDisplays()) {
                if (display.getDisplayId() != Display.DEFAULT_DISPLAY) {
                    target = display;
                    break;
                }
            }
        }
        if (target == null)
            return;
        try {
            mOverlayWasEnabled = JNIdc.vmuOverlayEnabled();
            mVmuPresentation = new VmuPresentation(this, target);
            // Fix 4: direct host reference for the VMU image import
            // picker (the panel's context-unwrap route was unreliable).
            mVmuPresentation.setHostActivity(this);
            mVmuPresentation.setOnDismissListener(dialog -> mVmuPresentation = null);
            mVmuPresentation.show();
            // The VMU now lives on the bottom screen: hide the corner overlay
            if (mOverlayWasEnabled)
                JNIdc.setVmuOverlayEnabled(false);
            Log.i("flycast", "XD: VMU presentation shown on display " + target.getDisplayId());
        } catch (Exception e) {
            Log.e("flycast", "XD: failed to show VMU presentation", e);
            mVmuPresentation = null;
        }
    }

    // XD VMU-3 Fix 9: the VMU Screen settings live on the TOP screen
    // now, in a Dialog hosted by this activity (VmuFxDialog), so
    // opening them no longer squeezes the VMU picture on the bottom
    // screen. Fix 8 tried a Presentation aimed at the default
    // display, but Android forbids that: per the Presentation class
    // doc, creating a presentation on the main display makes show()
    // throw WindowManager.InvalidDisplayException — and on the Thor
    // the top screen IS the main display (display 0; the VMU's
    // bottom screen is display 4), so vc23's panel could never
    // appear and silently fell back to the bottom panel every time.
    // This activity's own window is on the top display, so a dialog
    // hosted here is on the top screen by construction — the same
    // route the stock Settings UI takes. Returns null only if the
    // dialog cannot even be constructed (the caller then falls back
    // to the legacy bottom panel, and logs that it did).
    VmuFxDialog createVmuFxDialog(VmuPresentation owner) {
        Display bottom = owner.getDisplay();
        int bottomId = bottom != null ? bottom.getDisplayId() : -1;
        Log.i("XD-VMU3", "VMU Screen: creating the settings dialog on this"
                + " activity's display (the VMU itself is on display "
                + bottomId + ")");
        try {
            return new VmuFxDialog(this, owner);
        } catch (Exception e) {
            Log.e("XD-VMU3", "VMU Screen: failed to create the settings dialog", e);
            return null;
        }
    }

    // XD VMU-3 Fix 15: the VMU Link menu takes the same route as
    // the VMU Screen settings — a Dialog hosted by this activity,
    // so it lands on the TOP display (see createVmuFxDialog for why
    // a Presentation aimed at the default display can never work
    // on the Thor). Two wins over the old bottom-screen panel: the
    // menu gets the big screen (the bottom panel overflowed it —
    // Host and the lower buttons were unreachable), and its IP
    // field sits in a normal focusable activity window, so the
    // on-screen keyboard raises on tap (an IME does not target a
    // Presentation window on a secondary display). Returns null
    // only if the dialog cannot even be constructed (the caller
    // then falls back to the bottom panel, and logs that it did).
    VmuLinkDialog createVmuLinkDialog(VmuPresentation owner) {
        Display bottom = owner.getDisplay();
        int bottomId = bottom != null ? bottom.getDisplayId() : -1;
        Log.i("XD-VMU3", "VMU Link: creating the link dialog on this"
                + " activity's display (the VMU itself is on display "
                + bottomId + ")");
        try {
            return new VmuLinkDialog(this, owner);
        } catch (Exception e) {
            Log.e("XD-VMU3", "VMU Link: failed to create the link dialog", e);
            return null;
        }
    }

    private void dismissVmuPresentation() {
        if (mVmuPresentation != null) {
            try {
                mVmuPresentation.dismiss();
            } catch (Exception ignored) {
            }
            mVmuPresentation = null;
        }
        // Restore the user's corner-overlay setting
        if (mOverlayWasEnabled)
            JNIdc.setVmuOverlayEnabled(true);
    }

    @Override
    protected void onDestroy() {
        DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (dm != null && mDisplayListener != null)
            dm.unregisterDisplayListener(mDisplayListener);
        dismissVmuPresentation();
        super.onDestroy();
    }

    @Override
    protected void doPause() {
        if (mView != null)
            mView.pause();
    }

    @Override
    protected void doResume() {
    	if (mView != null)
	        mView.resume();
    }

    @Override
    public boolean isSurfaceReady() {
        return mView != null && mView.isSurfaceReady();
    }

    @Override
    public void onGameStateChange(boolean started) {
        super.onGameStateChange(started);
        // XD Stage 3: re-assert the corner overlay is off while the VMU is on
        // the bottom screen (in case config was (re)loaded after we showed it)
        if (started && mVmuPresentation != null && mOverlayWasEnabled)
            JNIdc.setVmuOverlayEnabled(false);
        // XD Stage 5: the VMU bottom screen follows the game. This callback
        // comes from the core's Event::Resume (Emulator::start()) and
        // Event::Pause (Emulator::stop()) via JNI, so "started" really means
        // a game is running. Show the presentation when a game starts.
        // XD VMU-3 Fix 2: when the game stops, do NOT dismiss the
        // presentation anymore. Stage 5 dismissed it here, which left the
        // bottom screen empty after closing a game and made the Play VMU
        // button unreachable until the app was restarted. Keeping the
        // presentation shown makes the post-stop state match cold start:
        // panel present with its buttons, passive VMU view, Play VMU
        // tappable. showVmuOnSecondaryDisplay() is a no-op while the
        // presentation is alive and re-creates it if it is somehow gone
        // (e.g. its display was removed mid-game), so calling it on stop
        // covers both cases.
        runOnUiThread(new Runnable() {
            public void run() {
                DisplayManager dm = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                if (dm != null)
                    showVmuOnSecondaryDisplay(dm);
            }
        });
        runOnUiThread(new Runnable() {
            public void run() {
                if (started)
                    mView.showVGamepad();
            }
        });
    }

    // XD VMU-3: while Play VMU mode is active on the bottom screen, the
    // physical controller drives the emulated VMU instead of Flycast.
    // Key/motion events are forwarded to the Presentation and consumed;
    // everything else keeps the stock routing. (Play VMU can only be
    // active while no DC game is loaded — the native side enforces
    // that — so this never steals input from a running game.)
    // XD VMU-3 Fix 3 (item 4): this only covers events delivered to the
    // MAIN window. On the Thor, entering Play VMU means tapping the
    // bottom screen, which focuses the Presentation's window, and
    // Android delivers gamepad events to that focused window instead —
    // so on device this forwarding never fired. VmuPresentation now
    // forwards at its own dispatch level as well; both are needed.
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (mVmuPresentation != null && mVmuPresentation.handlePanelBack(event))
            return true;
        if (mVmuPresentation != null && mVmuPresentation.isPlayMode()
                && mVmuPresentation.handlePlayKey(event))
            return true;
        return super.dispatchKeyEvent(event);
    }

    @Override
    public boolean dispatchGenericMotionEvent(MotionEvent event) {
        if (mVmuPresentation != null && mVmuPresentation.isPlayMode()
                && mVmuPresentation.handlePlayMotion(event))
            return true;
        return super.dispatchGenericMotionEvent(event);
    }

    // XD VMU-3 Fix 3: Play VMU image import. The bottom screen's VMU
    // Image panel asks the user for a .bin through the standard
    // Android document picker (ACTION_OPEN_DOCUMENT — the system
    // picker, so Xue can use ZArchiver or any installed file
    // manager), following the codebase's AndroidStorage pattern
    // (startActivityForResult + a request code routed in
    // onActivityResult). The Presentation does the copy + validation.
    public void pickVmuImage() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent = Intent.createChooser(intent, "Select a VMU image (.bin)");
        try {
            startActivityForResult(intent, VmuPresentation.VMU_IMPORT_REQUEST);
        } catch (ActivityNotFoundException e) {
            Log.e("flycast", "XD: no file manager for VMU image import", e);
            if (mVmuPresentation != null)
                mVmuPresentation.onVmuImportFailed("No file manager available");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == VmuPresentation.VMU_IMPORT_REQUEST && mVmuPresentation != null)
            mVmuPresentation.onVmuImportResult(resultCode, data);
    }

    // Called from native code
    public void setVGamepadEditMode(boolean editing) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                mView.setVGamepadEditMode(editing);
            }
        });
    }

    // On-screen keyboard borrowed from SDL core android code
    class ShowTextInputTask implements Runnable {
        /*
         * This is used to regulate the pan&scan method to have some offset from
         * the bottom edge of the input region and the top edge of an input
         * method (soft keyboard)
         */
        static final int HEIGHT_PADDING = 15;

        public int x, y, w, h;

        public ShowTextInputTask(int x, int y, int w, int h) {
            this.x = x;
            this.y = y;
            this.w = w;
            this.h = h;

            /* Minimum size of 1 pixel, so it takes focus. */
            if (this.w <= 0) {
                this.w = 1;
            }
            if (this.h + HEIGHT_PADDING <= 0) {
                this.h = 1 - HEIGHT_PADDING;
            }
        }

        @Override
        public void run() {
            RelativeLayout.LayoutParams params = new RelativeLayout.LayoutParams(w, h + HEIGHT_PADDING);
            params.leftMargin = x;
            params.topMargin = y;
            if (mTextEdit == null) {
                mTextEdit = new DummyEdit(getApplicationContext(), NativeGLActivity.this);

                mLayout.addView(mTextEdit, params);
            } else {
                mTextEdit.setLayoutParams(params);
            }

            mTextEdit.setVisibility(View.VISIBLE);
            mTextEdit.requestFocus();

            InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
            imm.showSoftInput(mTextEdit, 0);

            mScreenKeyboardShown = true;
            Log.d("flycast", "ShowTextInputTask: run");
        }
    }

    private void showTextInput(int x, int y, int w, int h) {
        // Transfer the task to the main thread as a Runnable
        handler.post(new ShowTextInputTask(x, y, w, h));
    }

    public void hideTextInput() {
        Log.d("flycast", "hideTextInput " + (mTextEdit != null ? "mTextEdit != null" : ""));
        if (mTextEdit != null) {
            mTextEdit.postDelayed(new Runnable() {
                @Override
                public void run() {
                    // Note: On some devices setting view to GONE creates a flicker in landscape.
                    // Setting the View's sizes to 0 is similar to GONE but without the flicker.
                    // The sizes will be set to useful values when the keyboard is shown again.
                    mTextEdit.setLayoutParams(new RelativeLayout.LayoutParams(0, 0));

                    InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                    imm.hideSoftInputFromWindow(mTextEdit.getWindowToken(), 0);

                    mScreenKeyboardShown = false;

                    mView.requestFocus();
                }
            }, 50);
        }
    }

    // Called from native code
    public void showScreenKeyboard(boolean show) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!show && (mTextEdit == null || !mScreenKeyboardShown))
                    return;

                InputMethodManager imm = (InputMethodManager) getSystemService(Context.INPUT_METHOD_SERVICE);
                if (show != imm.isAcceptingText()) {
                    if (show)
                        showTextInput(0, 0, 16, 100);
                    else
                        hideTextInput();
                }
            }
        });
    }
}

/* This is a fake invisible editor view that receives the input and defines the
+ * pan&scan region
+ */
class DummyEdit extends View implements View.OnKeyListener {
    InputConnection ic;
    NativeGLActivity activity;

    class InputConnection extends BaseInputConnection {
        public InputConnection(boolean fullEditor) {
            super(DummyEdit.this, fullEditor);
        }

        @Override
        public boolean sendKeyEvent(KeyEvent event) {
            if (event.getKeyCode() == KeyEvent.KEYCODE_ENTER)
                activity.hideTextInput();
            return super.sendKeyEvent(event);
        }

        @Override
        public boolean commitText(CharSequence text, int newCursorPosition) {
            InputDeviceManager devManager = InputDeviceManager.getInstance();
            for (int i = 0; i < text.length(); ) {
                int cp = Character.codePointAt(text, i);
                if (cp == '\n') {
                    activity.hideTextInput();
                    return true;
                }
                devManager.keyboardText(cp);
                i += Character.charCount(cp);
            }
            return super.commitText(text, newCursorPosition);
        }

        @Override
        public boolean deleteSurroundingText(int beforeLength, int afterLength) {
            // Workaround to capture backspace key. Ref: http://stackoverflow.com/questions/14560344/android-backspace-in-webview-baseinputconnection
            // and https://bugzilla.libsdl.org/show_bug.cgi?id=2265
            if (beforeLength > 0 && afterLength == 0) {
                Log.d("flycast", "deleteSurroundingText before=" + beforeLength);
                KeyEvent downEvent = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL);
                downEvent.setSource(InputDevice.SOURCE_KEYBOARD);
                KeyEvent upEvent = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL);
                upEvent.setSource(InputDevice.SOURCE_KEYBOARD);
                boolean ret = true;
                // backspace(s)
                while (beforeLength-- > 0) {
                    boolean ret_key = sendKeyEvent(downEvent);
                    sendKeyEvent(upEvent);
                    ret = ret && ret_key;
                }
                return ret;
            }
            return super.deleteSurroundingText(beforeLength, afterLength);
        }
    }

    public DummyEdit(Context context, NativeGLActivity activity) {
        super(context);
        this.activity = activity;
        setFocusableInTouchMode(true);
        setFocusable(true);
        setOnKeyListener(this);
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public boolean onKey(View v, int keyCode, KeyEvent event) {
        /*
         * This handles the hardware keyboard input
         */
        InputDeviceManager devManager = InputDeviceManager.getInstance();
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (!event.isCtrlPressed() && (event.isPrintingKey() || event.getKeyCode() == KeyEvent.KEYCODE_SPACE))
                ic.commitText(new String(Character.toChars(event.getUnicodeChar())), 1);
            else
                devManager.keyboardEvent(event.getKeyCode(), true);
            return true;
        } else if (event.getAction() == KeyEvent.ACTION_UP) {
            devManager.keyboardEvent(event.getKeyCode(), false);
            return true;
        }
        return false;
    }

    @Override
    public boolean onKeyPreIme(int keyCode, KeyEvent event) {
        // As seen on StackOverflow: http://stackoverflow.com/questions/7634346/keyboard-hide-event
        // FIXME: Discussion at http://bugzilla.libsdl.org/show_bug.cgi?id=1639
        // FIXME: This is not a 100% effective solution to the problem of detecting if the keyboard is showing or not
        // FIXME: A more effective solution would be to assume our Layout to be RelativeLayout or LinearLayout
        // FIXME: And determine the keyboard presence doing this: http://stackoverflow.com/questions/2150078/how-to-check-visibility-of-software-keyboard-in-android
        // FIXME: An even more effective way would be if Android provided this out of the box, but where would the fun be in that :)
        if (event.getAction() == KeyEvent.ACTION_UP && keyCode == KeyEvent.KEYCODE_BACK) {
            if (activity.mTextEdit != null && activity.mTextEdit.getVisibility() == View.VISIBLE) {
//                activity.hideTextInput();
                KeyEvent downEvent = new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER);
                downEvent.setSource(InputDevice.SOURCE_KEYBOARD);
                ic.sendKeyEvent(downEvent);
                KeyEvent upEvent = new KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER);
                upEvent.setSource(InputDevice.SOURCE_KEYBOARD);
                ic.sendKeyEvent(upEvent);
            }
        }
        return super.onKeyPreIme(keyCode, event);
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN /* API 11 */;
        ic = new InputConnection(true);
        return ic;
    }
}
