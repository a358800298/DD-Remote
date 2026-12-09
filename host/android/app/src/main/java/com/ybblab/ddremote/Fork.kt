// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package com.ybblab.ddremote

/**
 * Settings for this personal fork of DD远程. The phone belongs to one owner who does not want any password at all,
 * so the two gates that official DD远程 puts in front of a connection are off:
 *
 * - [NO_OWNER_CHECK]: no "verify the owner" step. Official DD远程 asks for the system screen lock or biometrics
 *   before showing a pairing invitation or setting the access password, which makes a phone without any screen
 *   lock unusable. With this off, the phone's own UI is the only thing that can start pairing.
 * - [NO_PASSWORD]: no access password. The local-network path is opened on first launch, so a paired controller on
 *   the same Wi-Fi connects straight to the virtual screen.
 *
 * The engine itself additionally accepts running as root (`EngineMain`), for root managers that cannot switch the
 * uid to 2000. Every route that reaches the shell identity is still tried first; root is the last resort.
 *
 * Set either constant to false to get the official behaviour back. Do not weaken this on a phone that leaves the
 * house with sensitive data on it: without these gates, anyone who pairs once has lasting access.
 */
object Fork {
    const val NO_OWNER_CHECK = true
    const val NO_PASSWORD = true
}
