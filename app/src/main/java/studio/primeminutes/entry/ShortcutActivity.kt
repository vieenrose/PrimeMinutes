package studio.primeminutes.entry

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import studio.primeminutes.MainActivity

/**
 * Where the manifest shortcuts (res/xml/shortcuts.xml) land. The launcher starts a static shortcut with
 * FLAG_ACTIVITY_CLEAR_TASK: aimed at MainActivity it would destroy the screen of a live capture. This
 * one has a task of its own and hands the action to the running MainActivity (singleTask: onNewIntent).
 */
class ShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        intent?.action?.takeIf { it == RecordEntry.ACTION_START_RECORDING || it == RecordEntry.ACTION_SEARCH_MEETINGS }?.let {
            startActivity(Intent(this, MainActivity::class.java).setAction(it)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        finish()
    }
}
