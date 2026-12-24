// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package org.apache.log4j;

import java.util.logging.Level;

/**
 * Minimal stand-in for the log4j 1.2 {@code Logger} calls that the RomRaider classes compiled
 * by this experiment make. Forwards to java.util.logging so the PoC needs no log4j jar.
 * (A product-grade port would use log4j-over-slf4j or reload4j instead of this file.)
 */
public final class Logger {
    private final java.util.logging.Logger jul;

    private Logger(String name) {
        this.jul = java.util.logging.Logger.getLogger(name);
    }

    public static Logger getLogger(Class<?> clazz) {
        return new Logger(clazz.getName());
    }

    public static Logger getLogger(String name) {
        return new Logger(name);
    }

    public boolean isTraceEnabled() {
        return jul.isLoggable(Level.FINER);
    }

    public boolean isDebugEnabled() {
        return jul.isLoggable(Level.FINE);
    }

    public boolean isInfoEnabled() {
        return jul.isLoggable(Level.INFO);
    }

    public void trace(Object message) {
        jul.log(Level.FINER, String.valueOf(message));
    }

    public void debug(Object message) {
        jul.log(Level.FINE, String.valueOf(message));
    }

    public void debug(Object message, Throwable t) {
        jul.log(Level.FINE, String.valueOf(message), t);
    }

    public void info(Object message) {
        jul.log(Level.INFO, String.valueOf(message));
    }

    public void warn(Object message) {
        jul.log(Level.WARNING, String.valueOf(message));
    }

    public void warn(Object message, Throwable t) {
        jul.log(Level.WARNING, String.valueOf(message), t);
    }

    public void error(Object message) {
        jul.log(Level.SEVERE, String.valueOf(message));
    }

    public void error(Object message, Throwable t) {
        jul.log(Level.SEVERE, String.valueOf(message), t);
    }
}
