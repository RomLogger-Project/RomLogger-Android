// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import io.github.zawa356.romlogger.j2534.api.PassThruApi;

/**
 * Process-wide registry that tells the RomRaider-facing shim which {@link PassThruApi}
 * to use. RomRaider's connection classes construct their J2534 implementation themselves
 * (from a "library" string), so the API instance cannot be passed in directly.
 *
 * Research code (Issue #50): not thread-safe beyond a volatile reference, one binding at a time.
 */
public final class PassThruBinding {
    private static volatile PassThruApi api;

    private PassThruBinding() {
    }

    /** Installs the API used by every shim instance created afterwards; null uninstalls. */
    public static void install(PassThruApi passThruApi) {
        api = passThruApi;
    }

    /** @throws IllegalStateException when nothing is installed (never falls back to a fake). */
    public static PassThruApi require() {
        final PassThruApi current = api;
        if (current == null) {
            throw new IllegalStateException("No PassThruApi installed; call PassThruBinding.install() first");
        }
        return current;
    }
}
