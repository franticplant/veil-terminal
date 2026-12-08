package io.github.franticplant.veil.frontend

import io.github.franticplant.veil.engine.LogRing
import io.github.franticplant.veil.engine.SessionRegistry

/**
 * What the frontend needs from the app it runs in. The Application implements it; the frontend
 * never constructs a backend itself, so swapping the local engine for a brokered or VM-hosted one
 * does not touch this module.
 */
interface EngineHost {
    /** The app's sessions; they outlive any screen. */
    val sessions: SessionRegistry
    /** The app-side log, kept on disk so a failure survives the process that saw it. */
    val log: LogRing
    /** Saved hosts, shared by every screen (and, in dev builds, the dev API). */
    val profiles: Profiles
    /** Recent connections, separate from saved hosts; grouped by endpoint. */
    val history: History
    /** SSH keys in Android Keystore; also the sessions' login signer. */
    val sshKeys: SshKeys
    /** Terminal screen preferences, shared by every screen. */
    val uiPrefs: UiPrefs
    val buildInfo: BuildInfo
    /** Where sessions run, for display ("local", later "vm"). */
    val backendKind: String

    /**
     * Explicitly switches this process to the native engine after a VM failure. Returns false when
     * a live session would be lost or the switch is not possible.
     */
    fun useNativeEngine(): Boolean
}

/** Shown to the user; [devTools] builds carry the development control plane. */
data class BuildInfo(val versionName: String, val versionCode: Long, val devTools: Boolean)
