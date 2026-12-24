package app.tunely.mac

import java.io.File

/** Opens [app] when the user logs in to the Mac, without its window. */
class LoginItem(private val app: File?, private val agents: File = File(System.getProperty("user.home"), "Library/LaunchAgents")) {
    private val file = File(agents, "app.tunely.mac.plist")

    /** Only the installed app can be opened again, not a build run by hand. */
    val supported: Boolean get() = app != null

    var on: Boolean
        get() = file.isFile
        set(value) {
            if (!value) {
                file.delete()
                return
            }
            agents.mkdirs()
            file.writeText(
                """
                |<?xml version="1.0" encoding="UTF-8"?>
                |<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
                |<plist version="1.0">
                |<dict>
                |    <key>Label</key><string>app.tunely.mac</string>
                |    <key>ProgramArguments</key>
                |    <array>
                |        <string>/usr/bin/open</string><string>-g</string><string>${escape(app!!.path)}</string>
                |        <string>--args</string><string>$HIDDEN</string>
                |    </array>
                |    <key>RunAtLoad</key><true/>
                |</dict>
                |</plist>
                |""".trimMargin(),
            )
        }

    private fun escape(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        /** Tells Tunely to stay in the menu bar when it opens. */
        const val HIDDEN = "--hidden"
    }
}
