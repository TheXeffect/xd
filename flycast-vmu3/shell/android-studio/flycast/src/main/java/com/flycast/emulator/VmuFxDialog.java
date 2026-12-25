package com.flycast.emulator;

import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.StateListDrawable;
import android.os.Bundle;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/**
 * XD VMU-3 Fix 8/9: the VMU Screen settings, on the TOP screen.
 *
 * Xue's vc22 device test: the settings panel opened inside the
 * bottom screen's own Presentation, crammed on top of the VMU strip
 * — tiny rows, stretched-looking, hard to read — and while it was
 * open the GL area shrank to a short wide strip, squeezing the VMU
 * picture and making scale modes that differ only in the other
 * dimension (Zoom vs Full Width) indistinguishable. His fix: pop
 * the settings up on the TOP screen, keep the VMU on the bottom at
 * its regular size, and use the bigger screen properly — roomy
 * rows, larger text, and a real slider for pattern strength.
 *
 * Fix 8 implemented that as a second Presentation aimed at the
 * default display — and Xue's vc23 device test showed it never
 * appeared: the panel still opened on the bottom screen, identical
 * to vc22. Root cause (Fix 9): Android does not allow a
 * Presentation on the main display at all. The Presentation class
 * doc states it outright: "Creating a presentation on the main
 * display will result in WindowManager.InvalidDisplayException
 * being thrown when invoking show()." On the Thor the top screen
 * IS the main display (display 0; the VMU's bottom screen is
 * display 4), so every press of "VMU Screen" constructed the
 * presentation fine, threw at show(), and toggleFxSettings'
 * catch quietly fell back to the legacy bottom panel.
 *
 * So this panel is a plain Dialog hosted by NativeGLActivity
 * instead. The activity's window is on the top display, so the
 * dialog is on the top screen by construction — no display
 * enumeration, no presentation window, nothing for the system to
 * refuse. It is the same route the stock Settings UI takes when
 * the bottom panel's Settings button is pressed.
 *
 * The panel owns no settings state: every control reads/writes
 * VmuPresentation's fx fields and calls its onFxChanged(), so
 * changes persist exactly as before and apply LIVE — the VMU on
 * the bottom screen re-renders with each tweak while this panel
 * stays open. Closing (the "VMU Screen" button on the VMU
 * screen, which reads "Back" while this panel is open — Fix 11;
 * or the Back key, or the controller's B button) dismisses the
 * dialog and focus returns to whichever window had it.
 *
 * Controls follow the app's conventions: touch, or the physical
 * controller — D-pad moves focus between rows, A activates the
 * focused control (a focused slider takes D-pad Left/Right), B or
 * Back closes. While this panel is open the controller serves the
 * panel (the same modal bargain the stock Settings UI makes); a
 * Play VMU session keeps running underneath, it just isn't being
 * driven until the panel closes.
 *
 * The ghosting strength slider is the one new setting here: the
 * finer per-effect parameter other LCD-effect apps expose (see
 * VmuPresentation's Fix 8 note). Behavior modeled, no code taken
 * from any of them.
 *
 * Fix 10 (vc25) is layout only, from Xue's vc24 device test: the
 * panel did open on the top screen, but the Back button sat in
 * the top right corner — "harder to reach" — and the settings
 * block stretched down the screen. Now the settings hug the top,
 * open space fills the middle, and Back sits at the bottom
 * right, clear of the last settings row.
 *
 * Fix 11 (vc26) is layout + close-route, from Xue's vc25 device
 * test: "It's cut off. I told you guys to move the rest of it
 * up. It's cut." — and "I can't even get back." Cause: Fix 10
 * stacked a WRAP_CONTENT-height ScrollView above a weight-1
 * spacer and the footer inside a plain vertical LinearLayout.
 * The settings rows total roughly 680 dp (five button rows at
 * the 64 dp minimum plus margins, two slider rows, title, hint,
 * root padding) — taller than the top display's usable height —
 * so the ScrollView claimed the content's full height in the
 * first measure pass, the weighted spacer collapsed to zero,
 * and the footer was measured/laid out at (or past) the
 * window's bottom edge: the Back button rendered clipped off
 * the bottom of the screen, untappable. Fix: the ScrollView
 * now takes height 0 with weight 1 — exactly the space the
 * window itself leaves under the header and hint on the real
 * display — and the rows keep their natural heights and scroll
 * inside that bounded viewport (touch scrolls natively; with
 * the controller, D-pad focus moving onto a row scrolls it
 * into view). Nothing is stacked below the viewport, so
 * nothing can be pushed past the bottom edge and clipped.
 *
 * Fix 11 also removes the panel's Back button entirely, on
 * Xue's word ("Remove that back button and add it to the VM
 * screen"): the existing "VMU Screen" button on the VMU screen
 * is the toggle now — while this panel is open it reads
 * "Back", tapping it closes the panel and the VMU screen shows
 * again, and it returns to "VMU Screen" on every close path.
 * VmuPresentation owns that label and keeps it in sync (see
 * setFxSettingsOpen there); the controller's B / Back still
 * closes the panel from here, as before.
 */
public final class VmuFxDialog extends Dialog {

    // Same Dreamcast-controller palette as VmuPresentation's panel
    // theme (kept local so this class stands alone).
    private static final int DC_BODY_TOP = Color.rgb(0xF2, 0xF2, 0xF2);
    private static final int DC_BODY_BOTTOM = Color.rgb(0xC6, 0xC6, 0xC6);
    private static final int DC_BODY_PRESSED_TOP = Color.rgb(0xD9, 0xD9, 0xD9);
    private static final int DC_BODY_PRESSED_BOTTOM = Color.rgb(0xAC, 0xAC, 0xAC);
    private static final int DC_TEXT = Color.rgb(0x22, 0x22, 0x22);
    private static final int DC_BLUE = Color.rgb(0x00, 0x57, 0xA8);
    private static final int DC_GREEN = Color.rgb(0x00, 0xA6, 0x51);
    private static final int DC_RED = Color.rgb(0xED, 0x1C, 0x24);
    private static final int DC_YELLOW = Color.rgb(0xFF, 0xC9, 0x0E);
    private static final int DC_GRAY_ACCENT = Color.rgb(0x55, 0x55, 0x55);

    private final VmuPresentation owner;

    private Button scaleButton;
    private Button patternButton;
    private TextView strengthValue;
    private SeekBar strengthSeek;
    private Button ccButton;
    private Button ghostButton;
    private TextView ghostValue;
    private SeekBar ghostSeek;
    private Button filterButton;

    public VmuFxDialog(Context context, VmuPresentation owner) {
        super(context);
        this.owner = owner;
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

    /** Dreamcast-controller styling, same as VmuPresentation's panels. */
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

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(getContext());
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        p.setMargins(0, dp(5), 0, dp(5));
        r.setLayoutParams(p);
        return r;
    }

    private TextView label(String text) {
        TextView t = new TextView(getContext());
        t.setText(text);
        t.setTextColor(Color.rgb(0xdd, 0xdd, 0xdd));
        t.setTextSize(18);
        t.setMinWidth(dp(215));
        return t;
    }

    private LinearLayout.LayoutParams controlParams() {
        return new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
    }

    private TextView valueLabel() {
        TextView t = new TextView(getContext());
        t.setTextColor(Color.WHITE);
        t.setTextSize(18);
        t.setGravity(Gravity.CENTER);
        t.setMinWidth(dp(72));
        return t;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        LinearLayout root = new LinearLayout(getContext());
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(0x14, 0x14, 0x14));
        root.setPadding(dp(28), dp(20), dp(28), dp(20));

        // Header: title only. The panel carries no Back/close
        // button of its own (Fix 11 removed the footer button
        // Fix 10 had put at the bottom right): closing is the
        // "VMU Screen" button on the VMU screen — it reads
        // "Back" while this panel is open — or the controller's
        // B / Back key (dispatchKeyEvent below).
        LinearLayout header = new LinearLayout(getContext());
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(getContext());
        title.setText("VMU Screen");
        title.setTextColor(Color.WHITE);
        title.setTextSize(26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(title, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        root.addView(header);

        TextView hint = new TextView(getContext());
        hint.setText("Changes apply live — watch the VMU on the bottom screen.");
        hint.setTextColor(Color.rgb(0x99, 0x99, 0x99));
        hint.setTextSize(14);
        LinearLayout.LayoutParams hintParams = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        hintParams.setMargins(0, dp(6), 0, dp(10));
        root.addView(hint, hintParams);

        LinearLayout rows = new LinearLayout(getContext());
        rows.setOrientation(LinearLayout.VERTICAL);

        // Scale (GBA DS's scale modes): tap cycles Pixel Perfect /
        // Full Width / Zoom / Stretch / Edge Stretch.
        LinearLayout scaleRow = row();
        scaleRow.addView(label("Scale"));
        scaleButton = new Button(getContext());
        styleButton(scaleButton, DC_BLUE);
        scaleButton.setOnClickListener(v -> {
            owner.fxScaleMode = (owner.fxScaleMode + 1) % VmuPresentation.SCALE_LABELS.length;
            changed();
        });
        scaleRow.addView(scaleButton, controlParams());
        rows.addView(scaleRow);

        // Pattern (GBA DS "Shader"): tap cycles through the choices.
        LinearLayout patternRow = row();
        patternRow.addView(label("Pattern"));
        patternButton = new Button(getContext());
        styleButton(patternButton, DC_BLUE);
        patternButton.setOnClickListener(v -> {
            owner.fxPattern = (owner.fxPattern + 1) % VmuPresentation.SHADER_LABELS.length;
            changed();
        });
        patternRow.addView(patternButton, controlParams());
        rows.addView(patternRow);

        // Pattern strength (GBA DS lcd_strength): a real slider now —
        // 0..100 in steps of 5, like the setting it replaces.
        LinearLayout strengthRow = row();
        strengthRow.addView(label("Pattern strength"));
        strengthSeek = new SeekBar(getContext());
        strengthSeek.setMax(20);
        strengthSeek.setProgress(owner.fxStrength / 5);
        strengthSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser)
                    return;
                owner.fxStrength = progress * 5;
                owner.onFxChanged();
                strengthValue.setText(owner.fxStrength + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        strengthRow.addView(strengthSeek, controlParams());
        strengthValue = valueLabel();
        strengthRow.addView(strengthValue);
        rows.addView(strengthRow);

        // Color correction (GBA DS color_correction): tap toggles.
        LinearLayout ccRow = row();
        ccRow.addView(label("Colors"));
        ccButton = new Button(getContext());
        styleButton(ccButton, DC_YELLOW);
        ccButton.setOnClickListener(v -> {
            owner.fxColorCorrection = !owner.fxColorCorrection;
            changed();
        });
        ccRow.addView(ccButton, controlParams());
        rows.addView(ccRow);

        // LCD ghosting: GBA DS's On/Off toggle (On = its Light blend).
        LinearLayout ghostRow = row();
        ghostRow.addView(label("Ghosting"));
        ghostButton = new Button(getContext());
        styleButton(ghostButton, DC_RED);
        ghostButton.setOnClickListener(v -> {
            owner.fxGhosting = owner.fxGhosting == VmuPresentation.GH_OFF
                    ? VmuPresentation.GH_LIGHT : VmuPresentation.GH_OFF;
            changed();
        });
        ghostRow.addView(ghostButton, controlParams());
        rows.addView(ghostRow);

        // Ghosting strength (Fix 8): how much of the previous frame
        // the blend keeps, 0..95 in steps of 5 (50 = the Light blend
        // as shipped; 95 cap so the trail always converges).
        LinearLayout ghostStrengthRow = row();
        ghostStrengthRow.addView(label("Ghost strength"));
        ghostSeek = new SeekBar(getContext());
        ghostSeek.setMax(19);
        ghostSeek.setProgress(owner.fxGhostStrength / 5);
        ghostSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (!fromUser)
                    return;
                owner.fxGhostStrength = progress * 5;
                owner.onFxChanged();
                ghostValue.setText(owner.fxGhostStrength + "%");
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { }
            @Override public void onStopTrackingTouch(SeekBar sb) { }
        });
        ghostStrengthRow.addView(ghostSeek, controlParams());
        ghostValue = valueLabel();
        ghostStrengthRow.addView(ghostValue);
        rows.addView(ghostStrengthRow);

        // Scaling filter: tap cycles Sharp / Smooth / Scale2x /
        // Scale4x / hq2x / MMPX / xBR-lv2 / xBR-lv3 / OmniScale.
        LinearLayout filterRow = row();
        filterRow.addView(label("Scaling filter"));
        filterButton = new Button(getContext());
        styleButton(filterButton, DC_GRAY_ACCENT);
        filterButton.setOnClickListener(v -> {
            owner.fxFilter = (owner.fxFilter + 1) % VmuPresentation.FILTER_LABELS.length;
            changed();
        });
        filterRow.addView(filterButton, controlParams());
        rows.addView(filterRow);

        // Fix 11: the settings hug the TOP of the screen (Xue's
        // Fix 10 ask, kept) — but inside a viewport that is
        // guaranteed to fit the window. The ScrollView gets
        // height 0 with weight 1, so the window itself measures
        // out exactly the space left under the header and hint
        // on the real display, whatever that height is; the rows
        // keep their natural heights and scroll inside it when
        // they are taller than the space (on the Thor they are:
        // ~680 dp of rows). No footer, no spacer, nothing stacked
        // below the viewport — so nothing can be pushed past the
        // bottom edge and clipped the way Fix 10's wrap-content
        // ScrollView left the footer. Touch scrolls natively;
        // with the controller, D-pad focus moving onto a row
        // scrolls it into view.
        ScrollView scroll = new ScrollView(getContext());
        scroll.addView(rows);
        root.addView(scroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        Window w = getWindow();
        if (w != null) {
            // Fill the whole top screen with the panel: no dialog
            // frame, no dimmed border — the root paints the dark
            // background edge to edge.
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT);
            w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        }

        refreshLabels();
        scaleButton.requestFocus();

        // Fix 11 verification aid: once the window has laid the
        // panel out, log the real measured heights under XD-VMU3
        // — window vs viewport vs content — so a device logcat
        // proves the panel fits the actual top display.
        root.post(() -> Log.i("XD-VMU3", "VMU Screen panel fit: window height="
                + root.getHeight() + " px, scroll viewport=" + scroll.getHeight()
                + " px, settings content=" + rows.getHeight() + " px"));
    }

    /** A control changed a setting: apply it live, then re-label. */
    private void changed() {
        owner.onFxChanged();
        refreshLabels();
    }

    private void refreshLabels() {
        if (scaleButton != null)
            scaleButton.setText("Scale: " + VmuPresentation.SCALE_LABELS[owner.fxScaleMode]);
        if (patternButton != null)
            patternButton.setText("Pattern: " + VmuPresentation.SHADER_LABELS[owner.fxPattern]);
        if (strengthValue != null)
            strengthValue.setText(owner.fxStrength + "%");
        if (strengthSeek != null && strengthSeek.getProgress() != owner.fxStrength / 5)
            strengthSeek.setProgress(owner.fxStrength / 5);
        if (ccButton != null)
            ccButton.setText("Color correction: " + (owner.fxColorCorrection ? "On" : "Off"));
        if (ghostButton != null)
            ghostButton.setText("LCD ghosting: "
                    + (owner.fxGhosting != VmuPresentation.GH_OFF ? "On" : "Off"));
        if (ghostValue != null)
            ghostValue.setText(owner.fxGhostStrength + "%");
        if (ghostSeek != null) {
            if (ghostSeek.getProgress() != owner.fxGhostStrength / 5)
                ghostSeek.setProgress(owner.fxGhostStrength / 5);
            ghostSeek.setEnabled(owner.fxGhosting != VmuPresentation.GH_OFF);
        }
        if (filterButton != null)
            filterButton.setText("Scaling filter: " + VmuPresentation.FILTER_LABELS[owner.fxFilter]);
    }

    /**
     * B and Back close the panel (the app's convention), returning
     * focus to the bottom screen. D-pad and A fall through to the
     * focused control — focus navigation and slider adjustment are
     * the framework's.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                || event.getKeyCode() == KeyEvent.KEYCODE_BUTTON_B) {
            if (event.getAction() == KeyEvent.ACTION_UP && !event.isCanceled())
                dismiss();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }
}
