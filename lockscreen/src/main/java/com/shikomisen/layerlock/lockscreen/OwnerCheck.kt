package com.shikomisen.layerlock.lockscreen

import android.app.Activity
import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricPrompt
import android.os.Build
import android.os.CancellationSignal
import android.util.Log

/**
 * Confirms the person holding the phone is its owner — face, fingerprint, or their PIN, pattern or
 * password — through the system's own biometric prompt, without unlocking the device.
 *
 * The lock scene uses this to reveal notification content Android keeps private while locked, when
 * the user taps one. It deliberately does *not* unlock: unlocking while the lock scene occludes the
 * keyguard is the trigger for Nothing OS's stuck-SystemUI bug (OPEN-4), and the user only asked to
 * read, not to leave. The app learns nothing but "it's them"; biometrics and credentials never leave
 * the system, exactly as with the keyguard itself.
 *
 * Weak biometrics are accepted because that is what the system lock screen accepts for the same
 * reveal: face unlock on most phones, including the Nothing Phone 3, is class 2.
 */
internal object OwnerCheck {

    private const val TAG = "LayerLockOwnerCheck"

    /** Whether there is anything to check against: a secure lock, on a version with the prompt. */
    fun isAvailable(activity: Activity): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
            activity.getSystemService(KeyguardManager::class.java).isDeviceSecure

    /**
     * Shows the prompt; [onConfirmed] runs on the main thread if the owner is confirmed. Cancelling,
     * or failing, does nothing — the content simply stays hidden.
     */
    fun request(activity: Activity, onConfirmed: () -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return
        if (!activity.getSystemService(KeyguardManager::class.java).isDeviceSecure) return
        val executor = activity.mainExecutor
        val builder = BiometricPrompt.Builder(activity)
            .setTitle("Show notifications")
            .setSubtitle("Confirm it's you to see what your notifications say")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            builder.setAllowedAuthenticators(
                BiometricManager.Authenticators.BIOMETRIC_WEAK or BiometricManager.Authenticators.DEVICE_CREDENTIAL,
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            builder.setDeviceCredentialAllowed(true)
        } else {
            // Android 9 has no credential fallback in the prompt; it needs an explicit way out.
            builder.setNegativeButton("Cancel", executor) { _, _ -> }
        }
        // Face unlock should not need a second "Confirm" tap — the system lock screen does not.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) builder.setConfirmationRequired(false)

        runCatching {
            builder.build().authenticate(
                CancellationSignal(),
                executor,
                object : BiometricPrompt.AuthenticationCallback() {
                    override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult?) {
                        onConfirmed()
                    }

                    override fun onAuthenticationError(errorCode: Int, errString: CharSequence?) {
                        // Cancelled, timed out, locked out, or refused by the system: content stays hidden.
                        Log.i(TAG, "Owner check ended without confirmation: $errorCode $errString")
                    }
                },
            )
        }.onFailure { Log.w(TAG, "Owner check could not be shown", it) }
    }
}
