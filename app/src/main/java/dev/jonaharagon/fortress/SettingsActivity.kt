package dev.jonaharagon.fortress

import android.annotation.SuppressLint
import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.WindowInsets
import android.widget.Switch
import android.widget.TextView

/**
 * Work-profile-only configuration screen for the user-toggleable cross-profile hardening policies
 * NOT exported — launched only from MainActivity's work-profile state.
 * Each switch writes its SharedPreferences flag via [Hardening] and immediately
 * re-applies the whole posture ([Hardening.applyAll]); the same applier also runs on every
 * MainActivity.refresh() resume, so the stored state self-heals.
 *
 * These are profile-owner-component-only policies (non-delegatable, sadly), which is exactly why the
 * configuration lives in Fortress itself rather than an IPC companion app.
 */
class SettingsActivity : Activity() {

    /** Title + one-line description string resources for each [Hardening] toggle key. */
    private data class ToggleInfo(val titleRes: Int, val descRes: Int)

    private val toggleInfo: Map<String, ToggleInfo> = mapOf(
        Hardening.KEY_BLOCK_SHARE_INTO to ToggleInfo(R.string.hardening_share_into_title, R.string.hardening_share_into_desc),
        Hardening.KEY_BLOCK_SHARE_OUT to ToggleInfo(R.string.hardening_share_out_title, R.string.hardening_share_out_desc),
        Hardening.KEY_BLOCK_COPY_PASTE_OUT to ToggleInfo(R.string.hardening_copy_paste_title, R.string.hardening_copy_paste_desc),
        Hardening.KEY_BLOCK_CONTACT_SEARCH to ToggleInfo(R.string.hardening_contact_search_title, R.string.hardening_contact_search_desc),
        Hardening.KEY_BLOCK_CALLER_ID to ToggleInfo(R.string.hardening_caller_id_title, R.string.hardening_caller_id_desc),
        Hardening.KEY_BLOCK_NEARBY_NOTIFICATION to
            ToggleInfo(R.string.hardening_nearby_notification_title, R.string.hardening_nearby_notification_desc),
        Hardening.KEY_BLOCK_NEARBY_APP to ToggleInfo(R.string.hardening_nearby_app_title, R.string.hardening_nearby_app_desc),
        Hardening.KEY_BLOCK_SCREEN_CAPTURE to ToggleInfo(R.string.hardening_screen_capture_title, R.string.hardening_screen_capture_desc),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setDecorFitsSystemWindows(false)
        setContentView(R.layout.activity_settings)
        applyEdgeToEdgeInsets()

        val dpm = getSystemService(DevicePolicyManager::class.java)
        // Defensive: this screen only makes sense for the work-profile PO. The launch entry is already
        // gated to that state in MainActivity, but if reached otherwise, explain and show no controls.
        if (dpm == null || !dpm.isProfileOwnerApp(packageName)) {
            findViewById<TextView>(R.id.settings_intro).setText(R.string.settings_not_profile_owner)
            return
        }
        buildToggles()
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode") // using a framework switch by design to avoid dependencies
    private fun buildToggles() {
        val container = findViewById<android.view.ViewGroup>(R.id.toggles)
        val inflater = LayoutInflater.from(this)
        for (key in Hardening.KEYS) {
            val info = toggleInfo[key] ?: continue
            val row = inflater.inflate(R.layout.settings_toggle_row, container, false)
            val toggle = row.findViewById<Switch>(R.id.toggle_switch)
            // Every inflated row reuses the SAME view id (R.id.toggle_switch). Otherwise the framework's
            // savedInstanceState view-state SparseArray collides on that id across config changes (rotation,
            // dark mode, font scale), restoring every Switch to the LAST row's checked state AND firing the
            // listeners. That would overwrite the user's prefs, oops haha. onCreate already restores the truth from
            // SharedPreferences anyways, so opt these switches out of framework state saving.
            toggle.isSaveEnabled = false
            toggle.setText(info.titleRes)
            row.findViewById<TextView>(R.id.toggle_description).setText(info.descRes)
            toggle.isChecked = Hardening.isEnabled(this, key)
            toggle.setOnCheckedChangeListener { _, checked ->
                Hardening.setEnabled(this, key, checked)
                Hardening.applyAll(this)
            }
            container.addView(row)
        }
    }

    // Edge-to-edge insets mirroring MainActivity: pad the header content below the status bar and the
    // scroll content above the nav bar, plus both sides for display cutouts.
    // Base paddings captured once so a re-dispatch stays idempotent.
    private fun applyEdgeToEdgeInsets() {
        val header = findViewById<View>(R.id.header)
        val content = findViewById<View>(R.id.content)
        val headerL = header.paddingLeft
        val headerT = header.paddingTop
        val headerR = header.paddingRight
        val contentL = content.paddingLeft
        val contentR = content.paddingRight
        val contentB = content.paddingBottom
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            header.setPadding(headerL + bars.left, headerT + bars.top, headerR + bars.right, header.paddingBottom)
            content.setPadding(contentL + bars.left, content.paddingTop, contentR + bars.right, contentB + bars.bottom)
            insets
        }
    }
}
