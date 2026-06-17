package dev.jonaharagon.fortress

import android.app.Activity
import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.os.UserManager
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.TextView
import dev.jonaharagon.fortress.admin.FortressDeviceAdminReceiver

/**
 * Fortress entry point, shown in BOTH profiles.
 *
 * In the PERSONAL profile it creates the work profile via the standard DPC-first provisioning intent
 * (ACTION_PROVISION_MANAGED_PROFILE). In the WORK profile (detected via UserManager.isManagedProfile) it
 * instead shows work-profile management: a deep link to the Device admin apps settings, where turning Fortress off as the work
 * profile's admin removes the whole profile, plus hardening settings.
 *
 * In EITHER profile it offers "Install Freighter into this profile":
 * Freighter is the separate non-profile-owner app that performs cross-profile cloning, and it
 * must be installed in BOTH profiles unless you only want it to enable some system apps like Vanadium.
 * Each Fortress copy prompts you to install the BUNDLED Freighter into its own
 * profile (see [FreighterInstallActivity]); the user then grants the Connected Apps consent and clones
 * apps via Freighter.
 */
class MainActivity : Activity() {

    private enum class State { CAN_PROVISION, PROFILE_EXISTS, IN_WORK_PROFILE, UNAVAILABLE }

    private lateinit var status: TextView
    private lateinit var createButton: Button
    private lateinit var freighterButton: Button

    /** Explanation of what Freighter is; shown/hidden together with the install button. */
    private lateinit var freighterExplanation: View

    /** Work-profile-only entry into the cross-profile hardening settings. */
    private lateinit var openSettingsButton: Button

    /** Work-profile-only card: removal guidance and a deep link to the Device admin apps list. */
    private lateinit var removeProfileCard: View

    /** Personal-side-only hint: the personal Fortress is a setup tool and can be uninstalled post-setup. */
    private lateinit var personalUninstallHint: View

    /** True iff this copy runs INSIDE the managed (work) profile (UserManager.isManagedProfile). */
    private var inWorkProfile = false

    /** Set when the wizard returns RESULT_OK but the profile is not visible yet. */
    private var awaitingProfile = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Draw edge-to-edge so the header paints BEHIND the status bar (insets handled below).
        window.setDecorFitsSystemWindows(false)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        createButton = findViewById<Button>(R.id.create_button).apply {
            setOnClickListener { startProvisioning() }
        }
        freighterButton = findViewById<Button>(R.id.freighter_install_button).apply {
            setOnClickListener { installFreighter() }
        }
        freighterExplanation = findViewById(R.id.freighter_explanation)
        // Inline launch (no helper method) to keep MainActivity under detekt's TooManyFunctions threshold.
        openSettingsButton = findViewById<Button>(R.id.open_settings_button).apply {
            setOnClickListener { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) }
        }
        inWorkProfile = getSystemService(UserManager::class.java)?.isManagedProfile == true
        removeProfileCard = findViewById(R.id.remove_profile_card)
        personalUninstallHint = findViewById(R.id.personal_uninstall_hint)
        findViewById<Button>(R.id.remove_profile_button).setOnClickListener { openDeviceAdmins() }

        // Edge-to-edge insets. The header's background color paints behind the transparent status bar,
        // so here we pad its CONTENT below the status bar, the scroll content above the nav bar,
        // and BOTH sides for display cutouts (notch/waterfall in landscape — systemBars() does NOT include the cutout).
        // Again inlined (not a helper) to keep MainActivity's function count
        // under detekt's TooManyFunctions threshold without a suppression.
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

    /** Install the bundled Freighter app into THIS profile (user-confirmed). See [FreighterInstallActivity]. */
    private fun installFreighter() {
        startActivity(Intent(this, FreighterInstallActivity::class.java))
    }

    /** True if Freighter (the variant matching this build) is already installed in THIS profile. */
    private fun isFreighterInstalled(): Boolean = runCatching {
        packageManager.getPackageInfo(Freighter.packageName(this), 0)
        true
    }.getOrDefault(false)

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun currentState(): State {
        // Authoritative: this copy is running INSIDE the managed profile (UserManager.isManagedProfile).
        if (inWorkProfile) return State.IN_WORK_PROFILE
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (dpm.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)) {
            return State.CAN_PROVISION
        }
        // Provisioning not allowed and we're not in the work profile: either a work profile already
        // exists in this group, or the device doesn't support managed profiles.
        return if (managedProfileLikelyExists()) State.PROFILE_EXISTS else State.UNAVAILABLE
    }

    /**
     * Heuristic for the STATUS LABEL ONLY — no privileged decision rides on it: more than one
     * profile in our profile group implies a work profile exists. (Validated on-device.)
     *
     * Something to note: a private space / clone profile also bumps this count,
     * so a device that has one can over-report a work profile.
     * There is no PUBLIC per-user `UserManager.isManagedProfile(userId)` to disambiguate cheaply
     * (the no-arg form only reports the CURRENT user, and the per-user overload is @SystemApi).
     * The authoritative create gate is `dpm.isProvisioningAllowed`, so the only effect is
     * a cosmetic status-label mismatch, never a wrong action. Left as-is deliberately.
     */
    private fun managedProfileLikelyExists(): Boolean {
        val um = getSystemService(UserManager::class.java)
        return (um?.userProfiles?.size ?: 1) > 1
    }

    private fun refresh() {
        // The "Install Freighter" action is independent of provisioning: offer it whenever Freighter is not
        // yet installed in THIS profile (personal OR work-profile copy). Once installed, hide it.
        val freighterInstalled = isFreighterInstalled()
        freighterButton.visibility = if (freighterInstalled) View.GONE else View.VISIBLE
        // The explanation only makes sense alongside the install action; hide it once Freighter is in.
        freighterExplanation.visibility = freighterButton.visibility
        // In the WORK profile, once Freighter is installed, grant it the ENABLE_SYSTEM_APP delegation so its
        // "Enable system apps" picker works. Self-guards (PO + installed) and is idempotent; no-op in the
        // personal profile. Must be post-install, so it lives here rather than at provisioning.
        Freighter.ensureSystemAppDelegation(this)
        // Likewise, in the WORK profile grant the OPTIONAL Freezer add-on the PACKAGE_ACCESS delegation
        // (suspend/hide apps in the profile) once it has been installed.
        Freezer.ensurePackageAccessDelegation(this)
        // Grant the OPTIONAL Foreman add-on the APP_RESTRICTIONS delegation (push managed
        // configuration onto work-profile apps that declare a restrictions schema) once it has been
        // Ferried in. Self-guards (PO + installed) and is idempotent; no-op in the personal profile.
        Foreman.ensureAppRestrictionsDelegation(this)
        // Re-assert the user-configured cross-profile hardening. 
        // Self-guards (PO only) and is idempotent; no-op in the personal profile.
        Hardening.applyAll(this)
        // The hardening entry + removal card are work-profile-only.
        openSettingsButton.visibility = if (inWorkProfile) View.VISIBLE else View.GONE
        removeProfileCard.visibility = if (inWorkProfile) View.VISIBLE else View.GONE

        val state = currentState()
        // Personal-side only, and only once setup is done (Freighter installed): the personal Fortress is
        // just a setup tool and can be uninstalled here (it is not the profile owner, the work-profile
        // copy is). Hidden in the work profile, as well as before Freighter is installed.
        personalUninstallHint.visibility =
            if (state == State.PROFILE_EXISTS && freighterInstalled) View.VISIBLE else View.GONE

        when (state) {
            State.IN_WORK_PROFILE -> {
                createButton.visibility = View.GONE
                status.setText(R.string.status_in_work_profile)
            }
            State.PROFILE_EXISTS -> {
                awaitingProfile = false
                createButton.visibility = View.GONE
                status.setText(R.string.status_profile_exists)
            }
            State.CAN_PROVISION -> {
                createButton.visibility = View.VISIBLE
                if (awaitingProfile) {
                    // Returned from the wizard but the profile isn't visible to us yet.
                    status.setText(R.string.status_provision_started)
                    createButton.isEnabled = false
                } else {
                    status.setText(R.string.status_can_provision)
                    createButton.isEnabled = true
                }
            }
            State.UNAVAILABLE -> {
                // Inside a profile, or device doesn't support provisioning: no "create profile" here.
                createButton.visibility = View.GONE
                status.setText(if (awaitingProfile) R.string.status_provision_started else R.string.status_unavailable)
            }
        }
    }

    // catch(RuntimeException) below is a trust boundary: OEM provisioning can throw various
    // RuntimeExceptions even after isProvisioningAllowed passed. We will log + show status, never crash.
    @Suppress("TooGenericExceptionCaught")
    private fun startProvisioning() {
        createButton.isEnabled = false // guard against duplicate taps; refresh() re-evaluates
        val dpm = getSystemService(DevicePolicyManager::class.java)
        if (!dpm.isProvisioningAllowed(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)) {
            refresh()
            return
        }
        val intent = Intent(DevicePolicyManager.ACTION_PROVISION_MANAGED_PROFILE)
            .putExtra(
                DevicePolicyManager.EXTRA_PROVISIONING_DEVICE_ADMIN_COMPONENT_NAME,
                FortressDeviceAdminReceiver.componentName(this),
            )
            // REQUIRED for our no-network / de-Googled audience. On Android 13+ the platform
            // otherwise tries to UPDATE the "device policy management role holder" over the network
            // BEFORE provisioning and aborts when offline. This extra forces offline provisioning.
            // No-op on API < 33.
            .putExtra(DevicePolicyManager.EXTRA_PROVISIONING_ALLOW_OFFLINE, true)
        // Deliberately NOT setting EXTRA_PROVISIONING_SKIP_ENCRYPTION. Obviously...
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQUEST_PROVISION)
        } catch (e: RuntimeException) {
            Log.w("Fortress", "provisioning launch failed", e)
            awaitingProfile = false
            // Re-render from real state so the Create button (disabled above to debounce taps) is
            // restored. A failed launch keeps us in the same (still-resumed) activity, so
            // onResume()->refresh() does not re-run on its own. Without this, button is stuck disabled.
            refresh()
        }
    }

    @Deprecated("Framework result API; Fortress avoids AndroidX result APIs.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PROVISION) {
            // RESULT_OK means only that the synchronous part of provisioning succeeded, not that the
            // whole flow completed. Authoritative completion is the work-profile
            // FortressDeviceAdminReceiver.onProfileProvisioningComplete. Reflect real state via
            // refresh() (runs next in onResume); mark a transient "finishing" state.
            awaitingProfile = resultCode == RESULT_OK
        }
    }

    // Open the "Device admin apps" settings list, where the user turns Fortress off to remove the work
    // profile. There is no public action for that list (MAIN-only in AOSP Settings), so use the exported,
    // non-contractual explicit component (verified to resolve on AOSP/GrapheneOS).
    private fun openDeviceAdmins() {
        val deviceAdmins = Intent().setComponent(ComponentName(SETTINGS_PACKAGE, DEVICE_ADMIN_SETTINGS_CLASS))
        try {
            startActivity(deviceAdmins)
        } catch (e: ActivityNotFoundException) {
            Log.w("Fortress", "Device admin apps screen not resolvable; trying Security settings", e)
            try {
                startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
            } catch (e2: ActivityNotFoundException) {
                Log.w("Fortress", "Security settings not resolvable", e2)
                status.setText(R.string.remove_profile_manual)
            }
        }
    }

    companion object {
        private const val REQUEST_PROVISION = 1

        // "Device admin apps" settings list. No public action exists for it (MAIN-only in AOSP Settings);
        // this exported activity-alias is non-contractual but resolves on AOSP/GrapheneOS.
        private const val SETTINGS_PACKAGE = "com.android.settings"
        private const val DEVICE_ADMIN_SETTINGS_CLASS = "com.android.settings.DeviceAdminSettings"
    }
}
