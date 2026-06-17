package dev.jonaharagon.fortress

import android.app.admin.DevicePolicyManager
import android.app.admin.PackagePolicy
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.UserManager
import android.util.Log
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver

/**
 * USER-CONFIGURABLE cross-profile hardening.
 *
 * Each of these is a profile-owner-component-only policy: none is one of the 11 delegatable
 * DELEGATION_* scopes (sad!), so unlike Freezer/Foreman the capability CANNOT be moved out of the PO
 * into a companion app. The only way to do a companion app would be with an IPC companion,
 * however, putting the configuration in Fortress itself (a non-exported settings screen +
 * this applier) is strictly lower attack surface than that.
 */
object Hardening {

    private const val TAG = "Fortress"

    /** SharedPreferences file holding the user's desired-state for each toggle (booleans). */
    const val PREFS = "hardening"

    // Pref keys. Each maps to one COMPARISON row. true means the user wants that flow BLOCKED.
    const val KEY_BLOCK_SHARE_INTO = "block_share_into_profile"      // §personal to work import
    const val KEY_BLOCK_SHARE_OUT = "block_share_out"                // work to personal share sheet (inverse mechanism, see KDoc)
    const val KEY_BLOCK_COPY_PASTE_OUT = "block_copy_paste_out"      // §work to personal clipboard
    const val KEY_BLOCK_CONTACT_SEARCH = "block_contact_search"      // cross-profile contact search
    const val KEY_BLOCK_CALLER_ID = "block_caller_id"                // cross-profile caller ID
    const val KEY_BLOCK_NEARBY_NOTIFICATION = "block_nearby_notification" // nearby notification streaming
    const val KEY_BLOCK_NEARBY_APP = "block_nearby_app"              // nearby app streaming
    const val KEY_BLOCK_SCREEN_CAPTURE = "block_screen_capture"      // screen captures profile-wide

    // Internal (NOT a user toggle, deliberately absent from KEYS so SettingsActivity never renders it):
    // tracks whether the work to personal share-out forward is currently installed, so [applyShareOut] can be
    // idempotent despite there being no public getter for cross-profile intent filters. Leading underscore
    // marks it non-user-facing.
    private const val PREF_SHARE_OUT_FORWARD_APPLIED = "_share_out_forward_applied"

    /** All toggle keys, in display order (used by [SettingsActivity] to render the switches). */
    val KEYS = listOf(
        KEY_BLOCK_SHARE_INTO,
        KEY_BLOCK_SHARE_OUT,
        KEY_BLOCK_COPY_PASTE_OUT,
        KEY_BLOCK_CONTACT_SEARCH,
        KEY_BLOCK_CALLER_ID,
        KEY_BLOCK_NEARBY_NOTIFICATION,
        KEY_BLOCK_NEARBY_APP,
        KEY_BLOCK_SCREEN_CAPTURE,
    )

    // Default = true (SECURE BY DEFAULT): an absent/never-touched pref means BLOCK the flow. An explicit
    // user opt-out writes `false` (see [setEnabled]) and overrides this default.
    fun isEnabled(context: Context, key: String): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(key, true)

    fun setEnabled(context: Context, key: String, value: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(key, value).apply()
    }

    /**
     * Reconcile every policy to the user's stored desired-state. No-op unless Fortress is the PROFILE
     * OWNER of this user (the work-profile copy, as the personal copy is not PO). Each policy is wrapped
     * in its own runCatching so one OEM/version oddity cannot abort the rest, and only mutates when the
     * live state differs from the desired state.
     */
    fun applyAll(context: Context) {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return
        if (!dpm.isProfileOwnerApp(context.packageName)) return
        val admin = FortressDeviceAdminReceiver.componentName(context)

        applyRestriction(dpm, admin, UserManager.DISALLOW_SHARE_INTO_MANAGED_PROFILE, isEnabled(context, KEY_BLOCK_SHARE_INTO))
        applyShareOut(dpm, admin, context, isEnabled(context, KEY_BLOCK_SHARE_OUT))
        applyRestriction(dpm, admin, UserManager.DISALLOW_CROSS_PROFILE_COPY_PASTE, isEnabled(context, KEY_BLOCK_COPY_PASTE_OUT))
        applyContactSearch(dpm, admin, isEnabled(context, KEY_BLOCK_CONTACT_SEARCH))
        applyCallerId(dpm, admin, isEnabled(context, KEY_BLOCK_CALLER_ID))
        applyNearby(dpm, isEnabled(context, KEY_BLOCK_NEARBY_NOTIFICATION), isEnabled(context, KEY_BLOCK_NEARBY_APP))
        applyScreenCapture(dpm, admin, isEnabled(context, KEY_BLOCK_SCREEN_CAPTURE))
    }

    private fun applyRestriction(
        dpm: DevicePolicyManager,
        admin: ComponentName,
        key: String,
        block: Boolean,
    ) {
        runCatching {
            // Compare against this admin's own set restrictions (getUserRestrictions(admin)), NOT
            // UserManager.hasUserRestriction. The latter is the EFFECTIVE state (could include a
            // system/parent-set restriction we didn't set), which would mis-compare and thrash a
            // clear/re-clear every resume. The getter read stays INSIDE runCatching so a read failure
            // is logged-and-skipped, not propagated to abort the other policies.
            if (dpm.getUserRestrictions(admin).getBoolean(key) == block) return@runCatching
            if (block) dpm.addUserRestriction(admin, key) else dpm.clearUserRestriction(admin, key)
            Log.i(TAG, "hardening: $key block=$block")
        }.onFailure { Log.e(TAG, "hardening: failed to set $key block=$block", it) }
    }

    // Work to personal share sheet (KEY_BLOCK_SHARE_OUT).
    // block=true (default) - no forward installed (the AOSP default already blocks sharing out).
    // block=false (user opted in) - install an ACTION_SEND/SEND_MULTIPLE cross-profile intent filter
    // with FLAG_PARENT_CAN_ACCESS_MANAGED so a work-profile send resolves to a personal-profile target.
    //
    // Idempotency: there is NO public getter for cross-profile intent filters, so we cannot read live state
    // the way the other appliers do. Instead we persist our own applied-marker and only mutate on a
    // transition. addCrossProfileIntentFilter is ADDITIVE (re-calling would stack duplicate filters), and
    // a per-resume clear+re-add would thrash. The marker lives in the same prefs file; it survives the
    // in-place killswitch update, but that is moot. Post-lockdown applyAll never runs again.
    private fun applyShareOut(dpm: DevicePolicyManager, admin: ComponentName, context: Context, block: Boolean) {
        runCatching {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val wantForward = !block
            // Marker read stays INSIDE runCatching (read failure logs-and-skips this policy).
            if (prefs.getBoolean(PREF_SHARE_OUT_FORWARD_APPLIED, false) == wantForward) return@runCatching
            if (wantForward) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_SEND)
                    addAction(Intent.ACTION_SEND_MULTIPLE)
                    addCategory(Intent.CATEGORY_DEFAULT)
                    // "*/*" stores base type "*", which IntentFilter.findMimeType matches against any
                    // concrete MIME — so every typed share is forwarded.
                    addDataType("*/*")
                }
                dpm.addCrossProfileIntentFilter(admin, filter, DevicePolicyManager.FLAG_PARENT_CAN_ACCESS_MANAGED)
            } else {
                // clearCrossProfileIntentFilters removes ALL of this admin's cross-profile intent filters.
                // Safe because the share-out forward is the sole filter Fortress installs.
                dpm.clearCrossProfileIntentFilters(admin)
            }
            prefs.edit().putBoolean(PREF_SHARE_OUT_FORWARD_APPLIED, wantForward).apply()
            Log.i(TAG, "hardening: share-out block=$block (forward installed=$wantForward)")
        }.onFailure { Log.e(TAG, "hardening: failed share-out block=$block", it) }
    }

    // Cross-profile contact search. API 34+ uses the non-deprecated PackagePolicy API, and 31–33 uses the
    // boolean setter (the function-level @Suppress covers the <34 deprecated calls, they are the only
    // API below 34 and are not yet deprecated there).
    // Block = an EMPTY allowlist (no package may read across)
    // unblock = null (allow all), the AOSP default.
    @Suppress("DEPRECATION")
    private fun applyContactSearch(dpm: DevicePolicyManager, admin: ComponentName, block: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val current = dpm.getManagedProfileContactsAccessPolicy()
                // clear whenever ANY policy is set, not only our exact shape, so a non-empty/foreign
                // policy is still reset.
                if (block && !isBlockingPolicy(current)) {
                    dpm.setManagedProfileContactsAccessPolicy(PackagePolicy(PackagePolicy.PACKAGE_POLICY_ALLOWLIST))
                    Log.i(TAG, "hardening: contact-search block=true (PackagePolicy)")
                } else if (!block && current != null) {
                    dpm.setManagedProfileContactsAccessPolicy(null)
                    Log.i(TAG, "hardening: contact-search block=false (cleared)")
                }
            } else if (dpm.getCrossProfileContactsSearchDisabled(admin) != block) {
                dpm.setCrossProfileContactsSearchDisabled(admin, block)
                Log.i(TAG, "hardening: contact-search block=$block (legacy)")
            }
        }.onFailure { Log.e(TAG, "hardening: failed contact-search block=$block", it) }
    }

    // Cross-profile caller ID. Same version split + block/unblock semantics as contact search.
    @Suppress("DEPRECATION")
    private fun applyCallerId(dpm: DevicePolicyManager, admin: ComponentName, block: Boolean) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val current = dpm.getManagedProfileCallerIdAccessPolicy()
                // Again, clear whenever ANY policy is set.
                if (block && !isBlockingPolicy(current)) {
                    dpm.setManagedProfileCallerIdAccessPolicy(PackagePolicy(PackagePolicy.PACKAGE_POLICY_ALLOWLIST))
                    Log.i(TAG, "hardening: caller-id block=true (PackagePolicy)")
                } else if (!block && current != null) {
                    dpm.setManagedProfileCallerIdAccessPolicy(null)
                    Log.i(TAG, "hardening: caller-id block=false (cleared)")
                }
            } else if (dpm.getCrossProfileCallerIdDisabled(admin) != block) {
                dpm.setCrossProfileCallerIdDisabled(admin, block)
                Log.i(TAG, "hardening: caller-id block=$block (legacy)")
            }
        }.onFailure { Log.e(TAG, "hardening: failed caller-id block=$block", it) }
    }

    // Treat any shape other than our empty-allowlist as not-our-block, so an unblock still resets it.
    // The leading SDK_INT guard is load-bearing for lint, not just defensive: PackagePolicy#policyType /
    // #packageNames are API 34 (UPSIDE_DOWN_CAKE). Both callers already sit inside a SDK_INT >= U guard, but
    // lint can't follow that across the call boundary, so the short-circuit here lets `NewApi` (fatal in
    // lintVitalRelease) verify the contract WITHOUT a @Suppress, and it stays correct (returns false) if a
    // future caller ever invokes it pre-34.
    private fun isBlockingPolicy(policy: PackagePolicy?): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            policy != null &&
            policy.policyType == PackagePolicy.PACKAGE_POLICY_ALLOWLIST &&
            policy.packageNames.isEmpty()

    // Both nearby policies (API 31; no version gate). 
    // Block = NEARBY_STREAMING_DISABLED
    // unblock = NEARBY_STREAMING_NOT_CONTROLLED_BY_POLICY (the AOSP default).
    private fun applyNearby(dpm: DevicePolicyManager, blockNotification: Boolean, blockApp: Boolean) {
        // Getter reads stay inside each runCatching (a read failure logs-and-skips that policy rather than
        // propagating to abort the rest (for per-policy isolation)
        val wantNotification = streamingPolicy(blockNotification)
        runCatching {
            if (dpm.getNearbyNotificationStreamingPolicy() != wantNotification) {
                dpm.setNearbyNotificationStreamingPolicy(wantNotification)
                Log.i(TAG, "hardening: nearby-notification block=$blockNotification")
            }
        }.onFailure { Log.e(TAG, "hardening: failed nearby-notification block=$blockNotification", it) }
        val wantApp = streamingPolicy(blockApp)
        runCatching {
            if (dpm.getNearbyAppStreamingPolicy() != wantApp) {
                dpm.setNearbyAppStreamingPolicy(wantApp)
                Log.i(TAG, "hardening: nearby-app block=$blockApp")
            }
        }.onFailure { Log.e(TAG, "hardening: failed nearby-app block=$blockApp", it) }
    }

    private fun streamingPolicy(block: Boolean): Int =
        if (block) {
            DevicePolicyManager.NEARBY_STREAMING_DISABLED
        } else {
            DevicePolicyManager.NEARBY_STREAMING_NOT_CONTROLLED_BY_POLICY
        }

    private fun applyScreenCapture(dpm: DevicePolicyManager, admin: ComponentName, block: Boolean) {
        runCatching {
            // Getter read inside runCatching (read failure logs-and-skips, doesn't abort other policies).
            if (dpm.getScreenCaptureDisabled(admin) == block) return@runCatching
            dpm.setScreenCaptureDisabled(admin, block)
            Log.i(TAG, "hardening: screen-capture block=$block")
        }.onFailure { Log.e(TAG, "hardening: failed screen-capture block=$block", it) }
    }
}
