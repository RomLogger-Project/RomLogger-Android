// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import java.io.ByteArrayOutputStream;

import com.romraider.io.j2534.api.ConfigItem;
import com.romraider.io.j2534.api.J2534;
import com.romraider.io.j2534.api.J2534Exception;
import com.romraider.io.j2534.api.J2534Impl.TxFlags;
import com.romraider.io.j2534.api.Version;

import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.api.J2534Filter;
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl;
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus;
import io.github.zawa356.romlogger.j2534.api.J2534Status;
import io.github.zawa356.romlogger.j2534.api.PassThruApi;
import io.github.zawa356.romlogger.j2534.api.PassThruMsg;
import io.github.zawa356.romlogger.j2534.api.PassThruVersion;
import io.github.zawa356.romlogger.j2534.api.SConfig;

/**
 * Implements RomRaider's Java-level J2534 client interface ({@code com.romraider.io.j2534.api.J2534})
 * on top of our JVM {@link PassThruApi}; no JNA, no native library, no Windows registry.
 *
 * This is our own implementation of that interface's contract (exceptions instead of status
 * codes, byte[] instead of PASSTHRU_MSG). It only exists in the opt-in interop experiment
 * because it links against GPL-2.0 RomRaider classes; see README.md.
 *
 * Message acceptance rule for the read helpers: a received message counts as response data
 * when RxStatus is 0 (plain receive), or when it is the echo of our own transmission
 * (RxStatus == TX_MSG_TYPE) and LOOPBACK was switched on through setConfig. Everything else
 * (start-of-message indications, break, TX done) is skipped.
 */
public final class PassThruJ2534Adapter implements J2534 {
    private final PassThruApi api;
    private final int protocolId;
    private boolean loopback;

    public PassThruJ2534Adapter(PassThruApi api, int protocolId) {
        if (api == null) throw new IllegalArgumentException("api");
        this.api = api;
        this.protocolId = protocolId;
    }

    @Override
    public int open() {
        final int[] deviceId = new int[1];
        check("PassThruOpen", api.passThruOpen(null, deviceId));
        return deviceId[0];
    }

    @Override
    public Version readVersion(int deviceId) {
        final PassThruVersion v = new PassThruVersion();
        check("PassThruReadVersion", api.passThruReadVersion(deviceId, v));
        return new Version(v.firmwareVersion, v.dllVersion, v.apiVersion);
    }

    @Override
    public int connect(int deviceId, int flags, int baud) {
        final int[] channelId = new int[1];
        check("PassThruConnect", api.passThruConnect(deviceId, protocolId, flags, baud, channelId));
        return channelId[0];
    }

    @Override
    public void setConfig(int channelId, ConfigItem... items) {
        if (items.length == 0) return;
        final SConfig[] configs = new SConfig[items.length];
        for (int i = 0; i < items.length; i++) {
            configs[i] = new SConfig(items[i].parameter, items[i].value);
        }
        check("PassThruIoctl (SET_CONFIG)", api.passThruIoctl(channelId, J2534Ioctl.SET_CONFIG, configs, null));
        // Only after the device accepted it: the echo of our own frames becomes response data.
        for (ConfigItem item : items) {
            if (item.parameter == J2534Config.LOOPBACK) loopback = item.value == 1;
        }
    }

    @Override
    public ConfigItem[] getConfig(int channelId, int... parameters) {
        if (parameters.length == 0) return new ConfigItem[0];
        final SConfig[] configs = new SConfig[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            configs[i] = new SConfig(parameters[i], -1);
        }
        check("PassThruIoctl (GET_CONFIG)", api.passThruIoctl(channelId, J2534Ioctl.GET_CONFIG, configs, null));
        final ConfigItem[] items = new ConfigItem[configs.length];
        for (int i = 0; i < configs.length; i++) {
            items[i] = new ConfigItem(configs[i].parameter, configs[i].value);
        }
        return items;
    }

    @Override
    public int startPassMsgFilter(int channelId, byte mask, byte pattern) {
        return startFilter(channelId, J2534Filter.PASS_FILTER, TxFlags.NO_FLAGS,
                new byte[] {mask}, new byte[] {pattern}, null);
    }

    @Override
    public int startPassMsgFilter(int channelId, byte[] mask, byte[] pattern) {
        return startFilter(channelId, J2534Filter.PASS_FILTER, TxFlags.NO_FLAGS, mask, pattern, null);
    }

    @Override
    public int startPassMsgFilter(int channelId, byte[] mask, byte[] pattern, TxFlags flag) {
        return startFilter(channelId, J2534Filter.PASS_FILTER, flag, mask, pattern, null);
    }

    @Override
    public int startBlockMsgFilter(int channelId, byte[] mask, byte[] pattern) {
        return startFilter(channelId, J2534Filter.BLOCK_FILTER, TxFlags.NO_FLAGS, mask, pattern, null);
    }

    @Override
    public int startBlockMsgFilter(int channelId, byte[] mask, byte[] pattern, TxFlags flag) {
        return startFilter(channelId, J2534Filter.BLOCK_FILTER, flag, mask, pattern, null);
    }

    @Override
    public int startFlowCntrlFilter(int channelId, byte[] mask, byte[] pattern, byte[] flowCntrl, TxFlags flag) {
        return startFilter(channelId, J2534Filter.FLOW_CONTROL_FILTER, flag, mask, pattern, flowCntrl);
    }

    @Override
    public byte[] fiveBaudInit(int channelId, byte[] input) {
        // Our API contract: FIVE_BAUD_INIT takes a ByteArray in, and a PassThruMsg whose data
        // receives the key bytes out (see PassThruApi KDoc; backend dependent).
        final PassThruMsg out = message(TxFlags.NO_FLAGS, new byte[0]);
        check("PassThruIoctl FIVE_BAUD_INIT", api.passThruIoctl(channelId, J2534Ioctl.FIVE_BAUD_INIT, input.clone(), out));
        clearBuffers(channelId);
        return out.data.clone();
    }

    @Override
    public byte[] fastInit(int channelId, byte[] input) {
        final PassThruMsg in = message(TxFlags.NO_FLAGS, input);
        final PassThruMsg out = message(TxFlags.NO_FLAGS, new byte[0]);
        check("PassThruIoctl FAST_INIT", api.passThruIoctl(channelId, J2534Ioctl.FAST_INIT, in, out));
        clearBuffers(channelId);
        return out.data.clone();
    }

    @Override
    public double getVbattery(int deviceId) {
        final int[] millivolts = new int[1];
        check("PassThruIoctl (READ_VBATT)", api.passThruIoctl(deviceId, J2534Ioctl.READ_VBATT, null, millivolts));
        return millivolts[0] / 1000.0;
    }

    @Override
    public void writeMsg(int channelId, byte[] data, long timeout, TxFlags flag) {
        final PassThruMsg[] msgs = {message(flag, data)};
        final int[] count = {1};
        check("PassThruWriteMsgs", api.passThruWriteMsgs(channelId, msgs, count, clampTimeout(timeout)));
        if (count[0] != 1) {
            throw new J2534Exception("PassThruWriteMsgs error: message was not sent");
        }
    }

    /** Fills {@code response} completely from consecutive messages or throws on timeout. */
    @Override
    public void readMsg(int channelId, byte[] response, long timeout) {
        final long deadline = System.currentTimeMillis() + timeout;
        int filled = 0;
        while (filled < response.length) {
            final long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                throw new J2534Exception(String.format(
                        "readMsg error: timeout expired waiting for %d more bytes", response.length - filled));
            }
            final PassThruMsg msg = readOne(channelId, remaining);
            if (msg == null || !isResponseData(msg)) continue;
            // A message longer than the space left is truncated, as callers size the buffer.
            final int n = Math.min(msg.data.length, response.length - filled);
            System.arraycopy(msg.data, 0, response, filled, n);
            filled += n;
        }
    }

    /** Collects everything that arrives during {@code maxWait} (used to drain the line). */
    @Override
    public byte[] readMsg(int channelId, long maxWait) {
        final long deadline = System.currentTimeMillis() + maxWait;
        final ByteArrayOutputStream collected = new ByteArrayOutputStream();
        long remaining = maxWait;
        do {
            final PassThruMsg msg = readOne(channelId, Math.max(remaining, 0));
            if (msg != null && isResponseData(msg)) collected.write(msg.data, 0, msg.data.length);
            remaining = deadline - System.currentTimeMillis();
        } while (remaining > 0);
        return collected.toByteArray();
    }

    /** Reads {@code numMsg} messages (plus the loopback echo when enabled) or throws on timeout. */
    @Override
    public byte[] readMsg(int channelId, int numMsg, long timeout) {
        int wanted = loopback ? numMsg + 1 : numMsg;
        final long deadline = System.currentTimeMillis() + timeout;
        final ByteArrayOutputStream collected = new ByteArrayOutputStream();
        while (wanted > 0) {
            final long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) {
                throw new J2534Exception(String.format(
                        "readMsg error: timeout expired waiting for %d more message(s)", wanted));
            }
            final PassThruMsg msg = readOne(channelId, remaining);
            if (msg == null || !isResponseData(msg)) continue;
            collected.write(msg.data, 0, msg.data.length);
            wanted--;
        }
        return collected.toByteArray();
    }

    @Override
    public void stopMsgFilter(int channelId, int msgId) {
        check("PassThruStopMsgFilter", api.passThruStopMsgFilter(channelId, msgId));
    }

    @Override
    public void clearBuffers(int channelId) {
        check("PassThruIoctl (CLEAR_TX_BUFFER)", api.passThruIoctl(channelId, J2534Ioctl.CLEAR_TX_BUFFER, null, null));
        check("PassThruIoctl (CLEAR_RX_BUFFER)", api.passThruIoctl(channelId, J2534Ioctl.CLEAR_RX_BUFFER, null, null));
    }

    @Override
    public void disconnect(int channelId) {
        check("PassThruDisconnect", api.passThruDisconnect(channelId));
    }

    @Override
    public void close(int deviceId) {
        check("PassThruClose", api.passThruClose(deviceId));
    }

    private int startFilter(int channelId, int type, TxFlags flag, byte[] mask, byte[] pattern, byte[] flowControl) {
        final int[] filterId = new int[1];
        check("PassThruStartMsgFilter", api.passThruStartMsgFilter(
                channelId, type, message(flag, mask), message(flag, pattern),
                flowControl == null ? null : message(flag, flowControl), filterId));
        // RomRaider clients expect a clean buffer after installing a filter.
        clearBuffers(channelId);
        return filterId[0];
    }

    /** One message or null when nothing arrived in time. Timeouts are not errors here. */
    private PassThruMsg readOne(int channelId, long timeoutMs) {
        final PassThruMsg[] msgs = new PassThruMsg[1];
        final int[] count = {1};
        final int status = api.passThruReadMsgs(channelId, msgs, count, clampTimeout(timeoutMs));
        if (status != J2534Status.STATUS_NOERROR
                && status != J2534Status.ERR_TIMEOUT
                && status != J2534Status.ERR_BUFFER_EMPTY) {
            check("PassThruReadMsgs", status);
        }
        return count[0] >= 1 ? msgs[0] : null;
    }

    private boolean isResponseData(PassThruMsg msg) {
        if (msg.rxStatus == 0) return true;
        return loopback && msg.rxStatus == J2534RxStatus.TX_MSG_TYPE;
    }

    private PassThruMsg message(TxFlags flag, byte[] data) {
        final PassThruMsg msg = new PassThruMsg();
        msg.protocolId = protocolId;
        msg.txFlags = flag.getValue();
        msg.data = data.clone();
        return msg;
    }

    private static int clampTimeout(long timeoutMs) {
        return (int) Math.max(0L, Math.min(timeoutMs, Integer.MAX_VALUE));
    }

    private void check(String operation, int status) {
        if (status == J2534Status.STATUS_NOERROR) return;
        throw new J2534Exception(String.format("%s error [%d:%s], %s",
                operation, status, J2534Status.INSTANCE.name(status), api.passThruGetLastError()));
    }
}
