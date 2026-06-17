package dev.jonaharagon.fortress.admin

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.UserManager
import android.util.Log
import dev.jonaharagon.fortress.Freighter
import dev.jonaharagon.fortress.Hardening
import dev.jonaharagon.fortress.R

/**
 * The device-admin component that makes Fortress the *profile owner* of the work profile it creates.
 *
 * Fortress-locked must declare a [DeviceAdminReceiver] with this exact fully-qualified
 * class name and the same android.app.device_admin metadata, or installing it as an update
 * would break profile-owner continuity.
 */
class FortressDeviceAdminReceiver : DeviceAdminReceiver() {

    override fun onProfileProvisioningComplete(context: Context, intent: Intent) {
        // Runs INSIDE the newly created work profile, where we are profile owner.
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admin = componentName(context)

        // Set the label first so the profile appears with its final name.
        dpm.setProfileName(admin, context.getString(R.string.profile_name))

        // ALLOW SIDELOADING IN THE WORK PROFILE.
        // My primary suggested workflow for users is to install everything inside the work profile
        // from an app store or browser inside the work profile. Users should always have this choice.
        val um = context.getSystemService(UserManager::class.java)
        val hadUnknownSourcesBlock = um?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) == true
        Log.i(TAG, "DISALLOW_INSTALL_UNKNOWN_SOURCES present at provisioning = $hadUnknownSourcesBlock")
        // Capture whether sideloading was actually enabled: the call must not throw AND the restriction
        // must read back as gone. This gates profile-enable below. A profile enabled while the
        // restriction lingers is live but can't install Freighter or anything the user sideloads (the whole
        // point above!!), a silently half-provisioned state we must NOT ship.
        val unknownSourcesCleared = runCatching {
            dpm.clearUserRestriction(admin, UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES)
        }.onFailure { Log.e(TAG, "failed to clear DISALLOW_INSTALL_UNKNOWN_SOURCES", it) }.isSuccess &&
            um?.hasUserRestriction(UserManager.DISALLOW_INSTALL_UNKNOWN_SOURCES) == false

        // Freighter Allowlist. Only a profile owner (Fortress) can permit a NON-PO package to request the
        // "Connected work & personal apps" consent, which Freighter needs to transmit apps.
        // allowlisting a name only permits it to request consent, so a same-name squatter still cannot
        // bind Freighter's signature-gated service. We allowlist the variant matching this build (debug
        // Fortress -> debug Freighter).
        val allowlisted = runCatching {
            dpm.setCrossProfilePackages(admin, setOf(Freighter.packageName(context)))
            Log.i(TAG, "Freighter allowlisted for cross-profile communication: ${Freighter.packageName(context)}")
        }.onFailure { Log.e(TAG, "failed to allowlist Freighter for cross-profile", it) }.isSuccess

        // Fail-closed: only ENABLE the profile once BOTH provisioning prerequisites are wired: the
        // Freighter cross-profile allowlist AND sideloading (unknown-sources cleared). A profile enabled
        // missing either is live but broken (can't host cloning, or can't install anything). Leave it
        // disabled so the user sees provisioning didn't finish and can remove and retry rather than ending
        // up with a half-working work profile. (The user may still choose never to install Freighter:
        // allowlisting only permits the connection, it does not require it.)
        if (allowlisted && unknownSourcesCleared) {
            // SECURE BY DEFAULT: reconcile the cross-profile hardening to the user's desired-state (which,
            // for a freshly provisioned profile with no prefs written yet, is every toggle ON.
            Hardening.applyAll(context)
            dpm.setProfileEnabled(admin)
            Log.i(TAG, "Work profile provisioned (Freighter allowlisted, sideloading enabled); profile enabled.")
        } else {
            Log.e(
                TAG,
                "provisioning incomplete (allowlisted=$allowlisted, unknownSourcesCleared=" +
                    "$unknownSourcesCleared); NOT enabling profile (fail-closed)",
            )
        }
    }

    override fun onEnabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin enabled.")
    }

    override fun onDisabled(context: Context, intent: Intent) {
        Log.i(TAG, "Device admin disabled.")
    }

    companion object {
        private const val TAG = "Fortress"

        fun componentName(context: Context): ComponentName =
            ComponentName(context.applicationContext, FortressDeviceAdminReceiver::class.java)
    }
}
