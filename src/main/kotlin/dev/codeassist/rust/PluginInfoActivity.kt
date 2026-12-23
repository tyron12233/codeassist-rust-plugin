package dev.codeassist.rust

import android.app.Activity
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView

/** What opening this app by itself shows. CodeAssist finds the plugin through this activity. */
class PluginInfoActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = TextView(this).apply {
            setPadding(48, 48, 48, 48)
            textSize = 16f
            text = "CodeAssist Rust\n\nA plugin for CodeAssist, not an app of its own. It adds Rust ${RustSdk.VERSION} with " +
                "Cargo and rust-analyzer.\n\nOpen CodeAssist, then Settings and tools > Plugins to allow it to run."
        }
        setContentView(ScrollView(this).apply { addView(text) })
    }
}
