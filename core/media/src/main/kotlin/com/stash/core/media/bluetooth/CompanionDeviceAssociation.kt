package com.stash.core.media.bluetooth

import android.app.Activity
import android.app.Application
import android.companion.AssociationInfo
import android.companion.AssociationRequest
import android.companion.BluetoothDeviceFilter
import android.companion.CompanionDeviceManager
import android.content.Context
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One-time Companion Device Manager association (Android 14+), by device address. Android lets a normal
 * app change a device's codec only with a privileged permission or with an association between Stash
 * and that device, which the system confirms with the user once; Stash asks for it only after a codec
 * call was refused for lack of it.
 */
interface CompanionDeviceAssociation {
    fun hasAssociation(address: String): Boolean
    fun forget(address: String)

    /**
     * System confirmation for [address]; [onResult] is called once with whether an association now exists.
     * The confirmation is a system Activity, so an Activity is needed to launch it.
     */
    fun requestAssociation(activity: Activity, address: String, displayName: String, onResult: (Boolean) -> Unit)
}

/**
 * [CompanionDeviceAssociation] over `CompanionDeviceManager`. The request filters on the headphones'
 * address, so the system dialog offers just them. Before Android 13 the callback says nothing about how
 * the confirmation went (only that the device was found), so the outcome is read back from the manager
 * once the Activity resumes; Android 13+ also reports it in `onAssociationCreated`. Nothing here throws:
 * [onResult] is called exactly once, false when anything goes wrong.
 */
@Singleton
class AndroidCompanionDeviceAssociation @Inject constructor(
    @ApplicationContext private val context: Context,
) : CompanionDeviceAssociation {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * Addresses whose confirmation succeeded. Android 12 and below has no reliable way to read the
     * associations back (the platform does not insist on them either), so this is what counts there;
     * from Android 13 on the manager's own list is authoritative.
     */
    private val remembered = context.getSharedPreferences("bluetooth_codec_associations", Context.MODE_PRIVATE)

    override fun hasAssociation(address: String): Boolean {
        if (Build.VERSION.SDK_INT < 33 && remembered.contains(address.uppercase())) return true
        val cdm = context.getSystemService(CompanionDeviceManager::class.java) ?: return false
        return try {
            if (Build.VERSION.SDK_INT >= 33) Api33.isAssociated(cdm, address) else isAssociatedLegacy(cdm, address)
        } catch (t: Throwable) {
            // No companion device service on this phone, or it will not say.
            false
        }
    }

    @Suppress("DEPRECATION") // The list of MAC addresses is all Android 12 and below expose.
    private fun isAssociatedLegacy(cdm: CompanionDeviceManager, address: String): Boolean =
        cdm.associations.any { it.equals(address, ignoreCase = true) }

    @Suppress("DEPRECATION")
    override fun forget(address: String) {
        remembered.edit().remove(address.uppercase()).apply()
        val cdm = context.getSystemService(CompanionDeviceManager::class.java) ?: return
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                cdm.myAssociations.filter { it.deviceMacAddress?.toString().equals(address, ignoreCase = true) }
                    .forEach { cdm.disassociate(it.id) }
            } else {
                cdm.associations.firstOrNull { it.equals(address, ignoreCase = true) }?.let { cdm.disassociate(it) }
            }
        } catch (_: RuntimeException) {
            // The system may already have revoked the association. Never retain the local record.
        }
    }

    override fun requestAssociation(activity: Activity, address: String, displayName: String, onResult: (Boolean) -> Unit) {
        val done = AtomicBoolean(false)
        val app = context.applicationContext as? Application ?: activity.application
        /** What to undo once it is over: the handler's pending checks and the Activity watcher. */
        val onDone = mutableListOf<() -> Unit>()
        fun finish(ok: Boolean) {
            if (!done.compareAndSet(false, true)) return
            onDone.forEach { runCatching(it) }
            if (ok) {
                remembered.edit().putString(address.uppercase(), address).apply()
                Log.i(TAG, "headphones authorized")
            }
            onResult(ok)
        }

        // The dialog closes with our Activity resuming, confirmed or not: that is the moment to read
        // the outcome back (the Android 12 callback never says), once the system has recorded it.
        val resumeWatcher = object : Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(resumed: Activity) {
                if (Build.VERSION.SDK_INT < 33 && resumed === activity && !done.get()) {
                    handler.postDelayed({ if (!done.get()) finish(hasAssociation(address)) }, SETTLE_AFTER_RESUME_MS)
                }
            }

            override fun onActivityCreated(createdActivity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(startedActivity: Activity) = Unit
            override fun onActivityPaused(pausedActivity: Activity) = Unit
            override fun onActivityStopped(stoppedActivity: Activity) = Unit
            override fun onActivitySaveInstanceState(savedActivity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(destroyedActivity: Activity) = Unit
        }
        onDone += { runCatching { app.unregisterActivityLifecycleCallbacks(resumeWatcher) } }

        // A confirmation that neither the callback nor the resume notices (a dialog that never paused us,
        // an Activity recreated meanwhile): keep asking the manager for a while, then give up.
        val poll = object : Runnable {
            override fun run() {
                if (done.get()) return
                if (hasAssociation(address)) finish(true) else handler.postDelayed(this, POLL_MS)
            }
        }
        onDone += { handler.removeCallbacks(poll) }
        val timeout = Runnable { finish(false) }
        onDone += { handler.removeCallbacks(timeout) }

        val cdm = context.getSystemService(CompanionDeviceManager::class.java)
        if (cdm == null) return finish(false)
        try {
            val filter = BluetoothDeviceFilter.Builder().setAddress(address).build()
            val builder = AssociationRequest.Builder().addDeviceFilter(filter)
            builder.setSingleDevice(true)
            val launch: (IntentSender) -> Unit = { sender ->
                try {
                    if (!done.get() && !activity.isFinishing && !activity.isDestroyed) {
                        activity.startIntentSenderForResult(sender, REQUEST_CODE, null, 0, 0, 0, null)
                    } else {
                        finish(false)
                    }
                } catch (e: IntentSender.SendIntentException) {
                    finish(false)
                }
            }
            val callback = if (Build.VERSION.SDK_INT >= 33) {
                Api33.callback(address, associated = { hasAssociation(address) }, launch = launch, finish = ::finish)
            } else {
                LegacyCallback(launch, ::finish)
            }
            app.registerActivityLifecycleCallbacks(resumeWatcher)
            handler.postDelayed(poll, POLL_MS)
            handler.postDelayed(timeout, TIMEOUT_MS)
            val request = builder.build()
            if (Build.VERSION.SDK_INT >= 33) cdm.associate(request, activity.mainExecutor, callback)
            else cdm.associate(request, callback, handler)
        } catch (t: Throwable) {
            Log.w(TAG, "companion association request failed", t)
            finish(false)
        }
    }

    /** The callback of Android 12 and below: the device was found (launch the confirmation), or it failed. */
    @Suppress("DEPRECATION") // onDeviceFound is how Android 12 and below say the confirmation can start.
    private class LegacyCallback(
        private val launch: (IntentSender) -> Unit,
        private val finish: (Boolean) -> Unit,
    ) : CompanionDeviceManager.Callback() {
        override fun onDeviceFound(intentSender: IntentSender) = launch(intentSender)
        override fun onFailure(error: CharSequence?) = finish(false)
    }

    /** Everything that touches API 33 classes, isolated so older devices never load it. */
    @RequiresApi(33)
    private object Api33 {
        /** Self-managed associations have no Bluetooth MAC; only a device association can match. */
        fun isAssociated(cdm: CompanionDeviceManager, address: String): Boolean =
            cdm.myAssociations.any { info ->
                info.deviceMacAddress?.toString()?.equals(address, ignoreCase = true) == true
            }

        fun callback(address: String, associated: () -> Boolean, launch: (IntentSender) -> Unit, finish: (Boolean) -> Unit) =
            object : CompanionDeviceManager.Callback() {
                override fun onAssociationPending(intentSender: IntentSender) = launch(intentSender)

                override fun onAssociationCreated(associationInfo: AssociationInfo) {
                    val mac = associationInfo.deviceMacAddress?.toString()
                    // The association the system made is ours when it is with these headphones; when it
                    // carries no address (a profile the system could not pin down), the manager's list decides.
                    finish(mac?.equals(address, ignoreCase = true) == true || (mac == null && associated()))
                }

                override fun onFailure(error: CharSequence?) = finish(false)
            }
    }

    private companion object {
        private const val TAG = "CompanionDeviceAssoc"
        private const val REQUEST_CODE = 0x4231

        /** After the confirmation Activity closes, how long before its outcome is read back. */
        private const val SETTLE_AFTER_RESUME_MS = 1_500L
        private const val POLL_MS = 2_000L
        private const val TIMEOUT_MS = 2 * 60_000L
    }
}
