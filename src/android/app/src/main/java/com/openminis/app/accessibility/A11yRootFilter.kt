package com.openminis.app.accessibility

/**
 * Pure selection rule for which window roots the accessibility CLI sees.
 *
 * Android's [android.accessibilityservice.AccessibilityService.getWindows]
 * lists every window the service can reach — including MiniPilot's own
 * leftover / overlay windows while another app is in the foreground. Walking
 * all of them put MiniPilot's chat nodes into `ui dump` of other apps (and
 * taps aimed at those coordinates hit the wrong window), so the CLI keeps
 * only the foreground app's windows.
 */
object A11yRootFilter {
    /**
     * @param packages packageName of each window root, null when the root
     *                 reports none (system overlays / floating child windows)
     * @param foreground packageName of the app the person is looking at; null
     *                   or blank when unknown (the old unfiltered behaviour)
     * @param hostPackage this app's packageName
     * @return indices into [packages] to keep, in their original order
     */
    fun keepIndices(packages: List<String?>, foreground: String?, hostPackage: String?): List<Int> {
        if (foreground.isNullOrBlank()) return packages.indices.toList()
        val matched = packages.indices.any { packages[it] == foreground }
        if (matched) {
            // Same-app secondary windows (e.g. a quick-app's floating cart bar)
            // and package-less child overlays belong to the foreground app.
            return packages.indices.filter { packages[it] == foreground || packages[it] == null }
        }
        // Foreground unknown among the roots: never fall back to our own
        // windows while another app is in front; keep the rest, or everything
        // when nothing else is left.
        val nonHost = packages.indices.filter { packages[it] != hostPackage }
        return nonHost.ifEmpty { packages.indices.toList() }
    }
}
