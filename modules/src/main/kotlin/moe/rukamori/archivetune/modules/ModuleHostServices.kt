/*
 * ArchiveTune (2026)
 * © Rukamori — github.com/rukamori
 * GPL-3.0 License | Contributors: see git history
 * Do not remove or alter this notice. - Per GPL-3.0 Section 4 & Section 5
 */

package moe.rukamori.archivetune.modules

/**
 * Host callbacks that built-in providers may use. The app installs the implementation at startup;
 * third-party modules cannot reach these unless they call the same built-in bridge.
 */
object ModuleHostServices {
    @Volatile
    var monochromeSessionProvider: (suspend (String) -> String?)? = null
}
