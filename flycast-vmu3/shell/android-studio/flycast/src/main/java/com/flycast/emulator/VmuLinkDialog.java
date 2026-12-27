package com.flycast.emulator;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Map;

/**
 * XD VMU-3 Fix 15 (vc30): the VMU Link menu on the TOP screen.
 *
 * Xue's live test of vc28: the link panel opened in the
 * bottom-screen panel stack and overflowed the Thor's short bottom
 * screen — the Host button and everything below it were
 * unreachable — and tapping the manual-IP field there never raised
 * the on-screen keyboard (he had to copy-paste the address), because
 * an IME does not target a Presentation window on a secondary
 * display.
 *
 * This dialog is the fix, built exactly like VmuFxDialog (Fix 9):
 * a plain Dialog hosted by NativeGLActivity, whose window is on
 * the top display, so the menu is on the top screen by
 * construction while the bottom screen keeps showing the VMU at
 * its normal size. The IP field is an ordinary EditText in an
 * ordinary focusable activity window — nothing here sets
 * FLAG_NOT_FOCUSABLE / FLAG_ALT_FOCUSABLE_IM or a hidden
 * soft-input mode — so tapping it raises the keyboard like any
 * other text field; it also asks for the IME explicitly on tap,
 * and the window is SOFT_INPUT_ADJUST_RESIZE so the menu reflows
 * above the keyboard instead of being covered by it.
 *
 * Layout follows the Fix 10/11 lesson from the settings dialog:
 * the scrollable middle (Host, discovered hosts, IP join, local
 * link, VMU switch) takes height 0 with weight 1 inside the
 * window, and the Unplug / Reset row sits BELOW the scroll area,
 * always on screen — nothing can be pushed past the bottom edge.
 *
 * No in-panel Back button (Fix 13 rule, kept): the bottom
 * screen's "VMU Link" button is the toggle — it reads "Back"
 * while this menu is open and closes it, and its label resets on
 * every close path (VmuPresentation.setLinkPanelOpen via the
 * dismiss listener the presentation installs). Controller B /
 * Back dismisses from here too, same as VmuFxDialog.
 *
 * All link actions and state stay in VmuPresentation (the
 * onLink* callbacks and refreshLinkPanel); this class only owns
 * the views, so the bottom-screen fallback panel and this menu
 * can never disagree about what a button does.
 */
public final class VmuLinkDialog extends Dialog {

    // Same Dreamcast-controller palette as VmuFxDialog /
    // VmuPresentation's panel theme (kept local so this class
    // stands alone).
    private static final int DC_BODY_TOP = Color.rgb(0xF2, 0xF2, 0xF2);
    private static final int DC_BODY_BOTTOM = Color.rgb(0xC6, 0xC6, 0xC6);
    private static final int DC_BODY_PRESSED_TOP = Color.rgb(0xD9, 0xD9, 0xD9);
    private static final int DC_BODY_PRESSED_BOTTOM = Color.rgb(0xAC, 0xAC, 0xAC);
    private static final int DC_TEXT = Color.rgb(0x22, 0x22, 0x22);
    private static final int DC_BLUE = Color.rgb(0x00, 0x57, 0xA8);
    private static final int DC_RED = Color.rgb(0xED, 0x1C, 0x24);
    private static final int DC_YELLOW = Color.rgb(0xFF, 0xC9, 0x0E);
    private static final int DC_PURPLE = Color.rgb(0x7D, 0x3C, 0x98);

    private final VmuPresentation owner;

    private TextView statusLabel;
    private LinearLayout hostsList;
    private EditText ipField;
    private Button viewButton;

    public VmuLinkDialog(Context context, VmuPresentation owner) {
        super(context);
        this.owner = owner;
        build();
    }

    private int dp(float v) {
        return Math.round(v * getContext().getResources().getDisplayMetrics().density);
    }

    private GradientDrawable dcBody(int top, int bottom, int accent) {
        GradientDrawable d = new GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, new int[] { top, bottom });
        d.setCornerRadius(dp(10));
        d.setStroke(dp(3), accent);
        return d;
    }

    /** Dreamcast-controller styling, same as VmuFxDialog's buttons. */
    private void styleButton(Button b, int accent) {
        StateListDrawable bg = new StateListDrawable();
        bg.addState(new int[] { android.R.attr.state_pressed },
                dcBody(DC_BODY_PRESSED_TOP, DC_BODY_PRESSED_BOTTOM, accent));
        bg.addState(new int[0], dcBody(DC_BODY_TOP, DC_BODY_BOTTOM, accent));
        b.setBackground(bg);
        b.setTextColor(DC_TEXT);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setTextSize(18);
        b.setMinHeight(dp(64));
    }

    private LinearLayout.LayoutParams panelButtonParams() {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, dp(4), 0, dp(4));
        return p;
    }

    private void build() {
        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(0x14, 0x14, 0x14));
        root.setPadding(dp(28), dp(20), dp(28), dp(20));

        TextView title = new TextView(getContext());
        title.setText("VMU Link");
        title.setTextColor(Color.WHITE);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        View rule = new View(getContext());
        GradientDrawable ruleBg = new GradientDrawable();
        ruleBg.setColor(DC_PURPLE);
        rule.setBackground(ruleBg);
        LinearLayout.LayoutParams ruleParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(3));
        ruleParams.setMargins(0, dp(8), 0, dp(10));
        root.addView(rule, ruleParams);

        statusLabel = new TextView(getContext());
        statusLabel.setTextColor(Color.rgb(0xdd, 0xdd, 0xdd));
        statusLabel.setTextSize(18);
        statusLabel.setGravity(Gravity.CENTER);
        root.addView(statusLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        // Scrollable middle: height 0 + weight 1 (the Fix 10/11
        // pattern) — the rows get exactly the space the window
        // leaves between the status line and the Unplug/Reset row,
        // so nothing is ever clipped off the bottom.
        LinearLayout content = new LinearLayout(getContext());
        content.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        Button hostButton = new Button(getContext());
        hostButton.setText("Host a link — wait for the other XD");
        styleButton(hostButton, DC_PURPLE);
        hostButton.setOnClickListener(v -> owner.onLinkHostPressed());
        content.addView(hostButton, panelButtonParams());

        TextView joinLabel = new TextView(getContext());
        joinLabel.setText("Join a host on your Wi-Fi:");
        joinLabel.setTextColor(Color.rgb(0x99, 0x99, 0x99));
        joinLabel.setTextSize(16);
        joinLabel.setGravity(Gravity.CENTER);
        content.addView(joinLabel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        hostsList = new LinearLayout(getContext());
        hostsList.setOrientation(LinearLayout.VERTICAL);
        content.addView(hostsList, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout ipRow = new LinearLayout(getContext());
        ipRow.setOrientation(LinearLayout.HORIZONTAL);
        ipRow.setGravity(Gravity.CENTER_VERTICAL);
        ipField = new EditText(getContext());
        ipField.setHint("or type the host's IP, e.g. 192.168.1.50");
        ipField.setTextColor(Color.rgb(0xee, 0xee, 0xee));
        ipField.setHintTextColor(Color.rgb(0x88, 0x88, 0x88));
        ipField.setTextSize(18);
        ipField.setSingleLine(true);
        // XD vc31: the input type is the XVMU fix, verbatim. This
        // field used TYPE_CLASS_NUMBER | TYPE_NUMBER_FLAG_DECIMAL,
        // whose keypad drops periods on common IMEs (typing lost
        // dots; pasting kept at most one) — the same bug XVMU had.
        // A digits-only key listener over a TEXT/URI raw input
        // type lets every dot through, typed or pasted. The field
        // stays fully focusable in touch mode and explicitly asks
        // for the keyboard on tap (see the class doc for why the
        // old bottom-panel field could never raise it).
        ipField.setKeyListener(android.text.method.DigitsKeyListener
                .getInstance("0123456789."));
        ipField.setRawInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        ipField.setImeOptions(EditorInfo.IME_ACTION_DONE);
        ipField.setFocusable(true);
        ipField.setFocusableInTouchMode(true);
        ipField.setOnClickListener(v -> showKeyboard());
        ipField.setOnFocusChangeListener((v, hasFocus) -> {
            if (hasFocus)
                showKeyboard();
        });
        ipRow.addView(ipField, new LinearLayout.LayoutParams(0, dp(64), 1f));
        Button joinButton = new Button(getContext());
        joinButton.setText("Join");
        styleButton(joinButton, DC_PURPLE);
        joinButton.setOnClickListener(v -> {
            String ip = ipField.getText() == null
                    ? "" : ipField.getText().toString().trim();
            owner.onLinkJoinIp(ip);
        });
        LinearLayout.LayoutParams joinParams = new LinearLayout.LayoutParams(
                dp(140), dp(64));
        joinParams.setMargins(dp(8), 0, 0, 0);
        ipRow.addView(joinButton, joinParams);
        LinearLayout.LayoutParams ipRowParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        ipRowParams.setMargins(0, dp(4), 0, dp(4));
        content.addView(ipRow, ipRowParams);

        Button localButton = new Button(getContext());
        localButton.setText("Link a second VMU on this device");
        styleButton(localButton, DC_PURPLE);
        localButton.setOnClickListener(v -> owner.onLinkLocalPressed());
        content.addView(localButton, panelButtonParams());

        viewButton = new Button(getContext());
        viewButton.setText("Viewing VMU 1");
        styleButton(viewButton, DC_BLUE);
        viewButton.setVisibility(View.GONE);
        viewButton.setOnClickListener(v -> owner.onLinkViewPressed());
        content.addView(viewButton, panelButtonParams());

        // Unplug / Reset: BELOW the scroll area, always reachable.
        LinearLayout bottomRow = new LinearLayout(getContext());
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        Button unplugButton = new Button(getContext());
        unplugButton.setText("Unplug link");
        styleButton(unplugButton, DC_RED);
        unplugButton.setOnClickListener(v -> owner.onLinkUnplugPressed());
        bottomRow.addView(unplugButton, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        Button resetButton = new Button(getContext());
        resetButton.setText("Reset VMU");
        styleButton(resetButton, DC_YELLOW);
        resetButton.setOnClickListener(v -> owner.onLinkResetPressed());
        LinearLayout.LayoutParams resetParams = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        resetParams.setMargins(dp(8), 0, 0, 0);
        bottomRow.addView(resetButton, resetParams);
        LinearLayout.LayoutParams bottomParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        bottomParams.setMargins(0, dp(8), 0, 0);
        root.addView(bottomRow, bottomParams);

        setContentView(root);

        Window w = getWindow();
        if (w != null) {
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            // The keyboard resizes the menu (scroll area shrinks)
            // instead of covering its lower half. No
            // FLAG_NOT_FOCUSABLE / FLAG_ALT_FOCUSABLE_IM is set
            // anywhere: this window takes focus and the IME.
            w.setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
                    | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        rebuildHosts(new java.util.HashMap<>());
    }

    private void showKeyboard() {
        ipField.requestFocus();
        InputMethodManager imm = (InputMethodManager) getContext()
                .getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null)
            imm.showSoftInput(ipField, InputMethodManager.SHOW_IMPLICIT);
    }

    /** Status line + VMU switch label, driven by VmuPresentation's poll. */
    void refresh(String statusText, String viewLabel) {
        if (statusLabel != null)
            statusLabel.setText(statusText);
        if (viewButton != null) {
            if (viewLabel != null) {
                viewButton.setVisibility(View.VISIBLE);
                viewButton.setText(viewLabel);
            } else {
                viewButton.setVisibility(View.GONE);
            }
        }
    }

    /** Rebuilds the discovered-host rows (name -> ip). */
    void rebuildHosts(Map<String, String> hosts) {
        if (hostsList == null)
            return;
        hostsList.removeAllViews();
        if (hosts.isEmpty()) {
            TextView none = new TextView(getContext());
            none.setText("No other XD found yet — on the other device, open VMU Link and tap Host");
            none.setTextColor(Color.rgb(0x99, 0x99, 0x99));
            none.setTextSize(16);
            none.setGravity(Gravity.CENTER);
            hostsList.addView(none);
            return;
        }
        for (final Map.Entry<String, String> e : hosts.entrySet()) {
            Button b = new Button(getContext());
            b.setText("Join " + e.getKey() + " — " + e.getValue());
            styleButton(b, DC_PURPLE);
            b.setOnClickListener(v -> owner.onLinkJoinIp(e.getValue()));
            hostsList.addView(b, panelButtonParams());
        }
    }

    // Controller Back / B closes the menu, like VmuFxDialog: the
    // Thor's gamepad events land in this dialog's window while it
    // is open. (A Back press that only hides the on-screen
    // keyboard is consumed by the IME before it reaches here.)
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (code == KeyEvent.KEYCODE_BACK
                || code == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.getAction() == KeyEvent.ACTION_UP
                    && !event.isCanceled())
                dismiss();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
