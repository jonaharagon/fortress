package dev.jonaharagon.fortress

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import java.security.SecureRandom

/**
 * Installs the BUNDLED Freighter APK ([Freighter.ASSET]) into the CURRENT profile.
 *
 * Flow:
 *  - stream the asset into a MODE_FULL_INSTALL session with setAppPackageName(Freighter's package) — the
 *    platform rejects a base APK whose package differs, and a DIFFERENT-signer package already holding
 *    Freighter's name makes the install fail at commit (signature continuity), which is the anti-squat
 *    bound for the cross-profile allowlist;
 *  - setRequireUserAction(USER_ACTION_REQUIRED), the system install prompt always shows; never silent
 *  - per-install RANDOM status action + EXTRA_SESSION_ID check, same API 31-32 implicit-export
 *    spoofing mitigation as before.
 *
 * No post-install signer pin is needed: the asset is Fortress's own, its integrity covered by
 * Fortress's APK signature, and the platform fully verifies the APK signature at commit.
 *
 * Shows a small "preparing the install" progress screen (NOT translucent, and present in recents) so
 * it stays a real foreground/returnable task while the asset streams: if the user backgrounds it
 * before the PENDING_USER_ACTION callback, firing the confirm startActivity from the background would
 * be BAL-blocked on API 34+ so the launch is deferred until window focus returns.
 */
class FreighterInstallActivity : Activity() {

    // Per-install RANDOM status action: on API 31-32 a dynamically registered receiver is implicitly
    // exported. A fixed action would be guessable, letting a co-resident app spoof a status broadcast.
    private val statusAction by lazy {
        val b = ByteArray(STATUS_NONCE_BYTES)
        SecureRandom().nextBytes(b)
        "$packageName.FREIGHTER_INSTALL_STATUS." + Freighter.toHex(b)
    }
    private var receiver: BroadcastReceiver? = null

    // Written on the worker thread before commit, read on the main thread in onInstallStatus.
    @Volatile private var committedSessionId = -1

    // BAL-safe confirm launch: the system confirmation must start from a FOREGROUND activity.
    // If the PENDING_USER_ACTION callback arrives while we lack window focus (user left
    // during the stream), stash the confirm intent and launch it once focus returns. Main thread only.
    private var focused = false
    private var pendingConfirm: Intent? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A RECREATED instance (restore after process death) lost the session/receiver state; don't
        // re-run an install. Finish quietly.
        if (savedInstanceState != null) {
            finish(); return
        }
        // A real foreground progress screen (not the old translucent no-UI host): keeps us a
        // resumed/returnable task while the asset streams, so the post-commit confirm launch is
        // BAL-allowed on API 34+
        setContentView(R.layout.activity_freighter_install)
        registerStatusReceiver()
        installAsync()
        // Stay alive until the install status arrives: the system prompt appears on top and our
        // context-registered receiver finishes us when the session resolves.
    }

    // ONE focus override (rather than onResume + onPause) tracks foreground state.
    // window focus is the clearest "safe to startActivity" signal.
    // A confirm intent deferred while backgrounded fires here once focus returns (the task is in recents).
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        focused = hasFocus
        if (hasFocus) pendingConfirm?.let { pendingConfirm = null; launchConfirm(it) }
    }

    /** Stream the bundled Freighter asset into a PackageInstaller session and commit. Off the main thread. */
    // catch(Throwable): trust/IO boundary on a worker thread. Any failure abandons the session and
    // finishes without crashing the host.
    @Suppress("TooGenericExceptionCaught")
    private fun installAsync() {
        Thread {
            val installer = packageManager.packageInstaller
            var sessionId = -1
            try {
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                // Ties the session to Freighter's package. The platform rejects a base APK whose package
                // differs, and the prompt names the real package.
                params.setAppPackageName(Freighter.packageName(this))
                // NEVER USER_ACTION_NOT_REQUIRED: The user confirms every install.
                // Unconditional: setRequireUserAction exists from API 31, the minSdk floor.
                params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_REQUIRED)
                sessionId = installer.createSession(params)
                committedSessionId = sessionId // status broadcasts must carry this id (anti-spoof)
                installer.openSession(sessionId).use { session ->
                    // The bundled APK is a single base APK (no splits). Length is unknown for a
                    // compressed asset, so write with lengthBytes=-1 (the platform sizes it).
                    assets.open(Freighter.ASSET).use { input ->
                        session.openWrite("freighter", 0, -1).use { out ->
                            input.copyTo(out, BUFFER)
                            session.fsync(out)
                        }
                    }
                    session.commit(buildStatusSender(sessionId))
                }
                Log.i(TAG, "Freighter install session $sessionId committed; awaiting user action")
            } catch (t: Throwable) {
                Log.e(TAG, "Freighter install failed before/at commit", t)
                if (sessionId >= 0) runCatching { installer.abandonSession(sessionId) }
                runOnUiThread { toastAndFinish(R.string.freighter_install_failed) }
            }
        }.start()
    }

    private fun registerStatusReceiver() {
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, statusIntent: Intent) = onInstallStatus(statusIntent)
        }
        receiver = r
        val filter = IntentFilter(statusAction)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(r, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(r, filter)
        }
    }

    // internal (not private): called from the anonymous BroadcastReceiver; private would force a
    // synthetic accessor (lint SyntheticAccessor).
    internal fun onInstallStatus(statusIntent: Intent) {
        val sid = statusIntent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (committedSessionId < 0 || sid != committedSessionId) {
            Log.w(TAG, "ignoring install status for unexpected session ($sid)")
            return
        }
        when (val status = statusIntent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = extraIntent(statusIntent)
                when {
                    confirm == null -> {
                        Log.w(TAG, "pending user action but no confirmation intent; aborting")
                        finish()
                    }
                    // Launch immediately only if foreground; user confirms, status callback fires again.
                    focused -> launchConfirm(confirm)
                    // Backgrounded mid-stream: launching now would be BAL-blocked on API 34+
                    // Defer to onWindowFocusChanged; the staged session just waits until the user returns.
                    else -> {
                        Log.i(TAG, "deferring Freighter install confirmation until foreground (BAL-safe)")
                        pendingConfirm = confirm
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                Log.i(TAG, "Freighter installed into this profile")
                toastAndFinish(R.string.freighter_install_done)
            }
            else -> {
                Log.w(TAG, "Freighter install did not succeed (status=$status)")
                toastAndFinish(R.string.freighter_install_failed)
            }
        }
    }

    /** Start the system install confirmation from the foreground and surface failures rather than finishing silently. */
    private fun launchConfirm(confirm: Intent) {
        Log.i(TAG, "launching system install confirmation for Freighter")
        runCatching { startActivity(confirm) }.onFailure {
            Log.e(TAG, "failed to launch install confirmation", it)
            toastAndFinish(R.string.install_confirm_failed)
        }
    }

    private fun toastAndFinish(msgRes: Int) {
        Toast.makeText(this, msgRes, Toast.LENGTH_LONG).show()
        finish()
    }

    /** A self-targeted broadcast IntentSender for PackageInstaller commit status callbacks. */
    private fun buildStatusSender(requestCode: Int): IntentSender {
        val intent = Intent(statusAction).setPackage(packageName)
        // FLAG_MUTABLE: the platform fills in the status extras, so the PendingIntent must be mutable.
        // Unconditional: FLAG_MUTABLE exists from API 31 (S), the minSdk floor.
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(this, requestCode, intent, flags).intentSender
    }

    private fun extraIntent(statusIntent: Intent): Intent? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            statusIntent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            statusIntent.getParcelableExtra(Intent.EXTRA_INTENT)
        }

    override fun onDestroy() {
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        // I am going to accept this currently, but dismissing this task from recents (or a process
        // kill) while a confirm is pending/deferred orphans a committed-but-unconfirmed PackageInstaller
        // session. Fails CLOSED, no install completes. The visible, recents-present
        // progress screen lets a user who merely backgrounded return and confirm, a swipe-away is
        // cancellation. (Freighter is a single small APK, so the window is narrow regardless.)
        super.onDestroy()
    }

    private companion object {
        const val TAG = "Fortress"
        const val BUFFER = 64 * 1024
        const val STATUS_NONCE_BYTES = 16
    }
}
