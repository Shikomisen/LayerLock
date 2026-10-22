package com.shikomisen.layerlock.lockscreen

import android.app.ActivityOptions
import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.Bundle

/**
 * Starting another app from the lock scene — a notification's tap action, the media app behind the
 * player.
 *
 * Whatever is launched starts behind the keyguard if the device is locked, and is what the user lands
 * on once they unlock on the system lock screen; this app never asks for the keyguard to be dismissed.
 */
internal object Launches {

    /**
     * Options that let a launch the visible lock scene makes on another app's behalf go through. From
     * Android 14 a `PendingIntent` sender has to opt in to lending its foreground status to the target.
     */
    fun fromVisibleScene(): Bundle = ActivityOptions.makeBasic().apply {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_IF_VISIBLE)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
        }
    }.toBundle()

    fun send(context: Context, intent: PendingIntent): Boolean =
        runCatching { intent.send(context, 0, null, null, null, null, fromVisibleScene()) }.isSuccess
}
