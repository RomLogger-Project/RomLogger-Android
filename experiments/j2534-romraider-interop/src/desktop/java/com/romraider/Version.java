// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package com.romraider;

/**
 * Stand-in for the class RomRaider's Ant build generates from Version.java.template.
 * Only the string constants are provided (the original also loads a Swing ImageIcon).
 * Written for the RomLogger interop experiment (Issue #50); values are placeholders.
 */
public final class Version {
    public static final String PRODUCT_NAME = "RomRaider (interop experiment)";
    public static final String VERSION = "0.0.0 interop";
    public static final String BUILDNUMBER = "0";
    public static final String SUPPORT_URL = "";
    public static final String ROM_REVISION_URL = "";
    public static final String ECU_DEFS_URL = "";
    public static final String LOGGER_DEFS_URL = "";
    public static final String CARS_DEFS_URL = "";
    public static final String RELEASE_NOTES = "";
    public static final int MIN_LOG_DEF_VERSION = 0;
    public static final String BUILD_ARCH = "";

    private Version() {
    }
}
