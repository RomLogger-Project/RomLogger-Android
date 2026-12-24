// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package com.romraider.io.j2534.api;

import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags;
import io.github.zawa356.romlogger.j2534.api.J2534Protocol;
import io.github.zawa356.romlogger.j2534.api.J2534TxFlags;
import io.github.zawa356.romlogger.j2534.romraider.PassThruBinding;
import io.github.zawa356.romlogger.j2534.romraider.PassThruJ2534Adapter;

/**
 * Drop-in replacement (same fully-qualified name) for RomRaider's JNA/Windows-DLL backed
 * J2534 implementation. Written for the RomLogger J2534 interop experiment (Issue #50);
 * it is NOT RomRaider's file and contains no JNA / native code.
 *
 * RomRaider's J2534Connection* classes do {@code new J2534Impl(Protocol.X, library)}
 * themselves, so the only way to run them unmodified on another J2534 provider is to put a
 * class with this name on the classpath instead of the original. Everything is delegated to
 * {@link PassThruJ2534Adapter} over the PassThruApi installed in {@link PassThruBinding}.
 *
 * Only the nested enum constants that the unmodified connection classes reference are
 * declared; numeric values come from our own J2534 constant tables.
 */
public final class J2534Impl implements J2534 {

    public enum Protocol {
        ISO9141(J2534Protocol.ISO9141),
        ISO14230(J2534Protocol.ISO14230),
        CAN(J2534Protocol.CAN),
        ISO15765(J2534Protocol.ISO15765);

        private final int value;

        Protocol(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    public enum Flag {
        ISO9141_NO_CHECKSUM(J2534ConnectFlags.ISO9141_NO_CHECKSUM);

        private final int value;

        Flag(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    public enum Config {
        DATA_RATE(J2534Config.DATA_RATE),
        LOOPBACK(J2534Config.LOOPBACK),
        P1_MAX(J2534Config.P1_MAX),
        P3_MIN(J2534Config.P3_MIN),
        P4_MIN(J2534Config.P4_MIN),
        PARITY(J2534Config.PARITY),
        ISO15765_BS(J2534Config.ISO15765_BS),
        ISO15765_STMIN(J2534Config.ISO15765_STMIN),
        DATA_BITS(J2534Config.DATA_BITS),
        BS_TX(J2534Config.BS_TX),
        STMIN_TX(J2534Config.STMIN_TX),
        ISO15765_WFT_MAX(J2534Config.ISO15765_WFT_MAX);

        private final int value;

        Config(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    public enum TxFlags {
        NO_FLAGS(0),
        ISO15765_FRAME_PAD(J2534TxFlags.ISO15765_FRAME_PAD),
        ISO15765_ADDR_TYPE(J2534TxFlags.ISO15765_ADDR_TYPE),
        CAN_29BIT_ID(J2534TxFlags.CAN_29BIT_ID),
        WAIT_P3_MIN_ONLY(J2534TxFlags.WAIT_P3_MIN_ONLY);

        private final int value;

        TxFlags(int value) {
            this.value = value;
        }

        public int getValue() {
            return value;
        }
    }

    private final J2534 delegate;

    /**
     * @param library ignored for loading (there is no DLL); kept for signature compatibility.
     */
    public J2534Impl(Protocol protocol, String library) {
        try {
            this.delegate = new PassThruJ2534Adapter(PassThruBinding.require(), protocol.getValue());
        } catch (RuntimeException e) {
            throw new J2534Exception(e.getMessage(), e);
        }
    }

    @Override
    public int open() {
        return delegate.open();
    }

    @Override
    public Version readVersion(int deviceId) {
        return delegate.readVersion(deviceId);
    }

    @Override
    public int connect(int deviceId, int flags, int baud) {
        return delegate.connect(deviceId, flags, baud);
    }

    @Override
    public void setConfig(int channelId, ConfigItem... items) {
        delegate.setConfig(channelId, items);
    }

    @Override
    public ConfigItem[] getConfig(int channelId, int... parameters) {
        return delegate.getConfig(channelId, parameters);
    }

    @Override
    public int startPassMsgFilter(int channelId, byte mask, byte pattern) {
        return delegate.startPassMsgFilter(channelId, mask, pattern);
    }

    @Override
    public int startPassMsgFilter(int channelId, byte[] mask, byte[] pattern) {
        return delegate.startPassMsgFilter(channelId, mask, pattern);
    }

    @Override
    public int startPassMsgFilter(int channelId, byte[] mask, byte[] pattern, TxFlags flag) {
        return delegate.startPassMsgFilter(channelId, mask, pattern, flag);
    }

    @Override
    public int startBlockMsgFilter(int channelId, byte[] mask, byte[] pattern) {
        return delegate.startBlockMsgFilter(channelId, mask, pattern);
    }

    @Override
    public int startBlockMsgFilter(int channelId, byte[] mask, byte[] pattern, TxFlags flag) {
        return delegate.startBlockMsgFilter(channelId, mask, pattern, flag);
    }

    @Override
    public int startFlowCntrlFilter(int channelId, byte[] mask, byte[] pattern, byte[] flowCntrl, TxFlags flag) {
        return delegate.startFlowCntrlFilter(channelId, mask, pattern, flowCntrl, flag);
    }

    @Override
    public byte[] fiveBaudInit(int channelId, byte[] input) {
        return delegate.fiveBaudInit(channelId, input);
    }

    @Override
    public byte[] fastInit(int channelId, byte[] input) {
        return delegate.fastInit(channelId, input);
    }

    @Override
    public double getVbattery(int deviceId) {
        return delegate.getVbattery(deviceId);
    }

    @Override
    public void writeMsg(int channelId, byte[] data, long timeout, TxFlags flag) {
        delegate.writeMsg(channelId, data, timeout, flag);
    }

    @Override
    public byte[] readMsg(int channelId, int numMsg, long timeout) {
        return delegate.readMsg(channelId, numMsg, timeout);
    }

    @Override
    public byte[] readMsg(int channelId, long maxWait) {
        return delegate.readMsg(channelId, maxWait);
    }

    @Override
    public void readMsg(int channelId, byte[] response, long timeout) {
        delegate.readMsg(channelId, response, timeout);
    }

    @Override
    public void stopMsgFilter(int channelId, int msgId) {
        delegate.stopMsgFilter(channelId, msgId);
    }

    @Override
    public void clearBuffers(int channelId) {
        delegate.clearBuffers(channelId);
    }

    @Override
    public void disconnect(int channelId) {
        delegate.disconnect(channelId);
    }

    @Override
    public void close(int deviceId) {
        delegate.close(deviceId);
    }
}
