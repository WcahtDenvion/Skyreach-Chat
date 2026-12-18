package com.denvion.splitseal

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Debug builds only: does what a wake-up from Google does (PushService), without Google, so the
 * closed-app path can be tested on an emulator:
 *
 *   adb shell cmd deviceidle tempwhitelist com.soonloop.app   (Google's wake-up gets this too)
 *   adb shell am broadcast -n com.soonloop.app/com.denvion.splitseal.PushTestReceiver -a com.denvion.splitseal.TEST_WAKE
 */
class PushTestReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val done = goAsync()
        val app = context.applicationContext
        Thread({
            try {
                PushWake.wake(app, "test")
            } finally {
                done.finish()
            }
        }, "push-test").start()
    }
}
