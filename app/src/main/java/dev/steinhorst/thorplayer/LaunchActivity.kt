package dev.steinhorst.thorplayer

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.util.Log
import android.view.Display

/**
 * Unsichtbarer Einstieg: startet das Karussell auf dem Display des letzten Modus –
 * getauscht = auf dem zweiten Display (kombinierte Ansicht), sonst auf dem Hauptdisplay.
 */
class LaunchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppState.init(this)
        val swapped = AppState.lastSwapped
        val target = if (swapped) {
            getSystemService(DisplayManager::class.java).displays
                .firstOrNull { it.displayId != Display.DEFAULT_DISPLAY }?.displayId ?: Display.DEFAULT_DISPLAY
        } else Display.DEFAULT_DISPLAY
        Log.i(TAG, "launch: swapped=$swapped -> display $target")
        val options = ActivityOptions.makeBasic().setLaunchDisplayId(target)
        startActivity(Intent(this, TopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), options.toBundle())
        finish()
    }
}
