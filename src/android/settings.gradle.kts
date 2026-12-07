pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // [T-android-vad] RealTimeCutVADLibraryForAndroid ships via JitPack
        // only. Same author and same underlying stack (Silero + ONNX Runtime +
        // WebRTC APM) as the RealTimeCutVADLibrary SPM package iOS already
        // uses, so both platforms segment speech with the same model and the
        // same tunables.
        maven { url = uri("https://jitpack.io") }
        // rclone.aar — the backup feature's remote destinations (SMB / WebDAV /
        // SFTP / S3 / FTP). Not published to any Maven repo: it is built from
        // deps/rclone-mobile by `deps/build_rclone_android.sh`, which is also
        // what produces the iOS XCFramework from the same Go sources and the
        // same trimmed backend list. Treated as a build artifact, not a vendored
        // binary — see docs/backup-restore-design.md §6.2.
        flatDir { dirs("app/libs") }
    }
}

rootProject.name = "Minis"
include(":app")
// [perf 2026-11-19] The Room layer and its models. Keeping them out of the
// app module means Room's KSP processor no longer re-analyzes all 875 files
// on every change.
include(":data")

// [P0-3, 19-audit-2026-12-04 §1.4/§2.3-1] pocket-agent used to be consumed as
// a hand-copied, stale-named jar (app/libs/pocket-agent-0.1.0-m1-p0.jar) that
// was .gitignore'd, so a clean clone could not build. Composite build: :app
// now depends on it as a real module, substituted automatically by group:name.
// A worktree of this repo cannot use the relative path (it would resolve
// inside .claude/worktrees), so -PpocketAgentDir selects the checked-out
// pocket-agent tree explicitly.
includeBuild(providers.gradleProperty("pocketAgentDir").orNull ?: "../../../pocket-agent")
