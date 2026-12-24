// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl;
import io.github.zawa356.romlogger.j2534.api.J2534Protocol;
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus;
import io.github.zawa356.romlogger.j2534.api.J2534Status;
import io.github.zawa356.romlogger.j2534.api.PassThruApi;
import io.github.zawa356.romlogger.j2534.api.PassThruMsg;
import io.github.zawa356.romlogger.j2534.api.PassThruVersion;
import io.github.zawa356.romlogger.j2534.api.SConfig;

/**
 * Test-only minimal PassThruApi with a synthetic SSM ECU behind an ISO9141 channel.
 * It records every call so tests can assert exactly how the RomRaider client configures
 * J2534. Transmit policy: only well-formed SSM 0xBF (init) and single-shot 0xA8 (address
 * read) frames to ECU 0x10 are accepted; everything else is refused with ERR_INVALID_MSG
 * and never reaches the synthetic ECU.
 *
 * Stand-in until the real device layer (PassThruDevice + VirtualKLineBackend) is integrated.
 */
final class SyntheticSsmPassThru implements PassThruApi {
    static final int DEVICE_ID = 1;
    static final int CHANNEL_ID = 7;
    static final byte[] ROM_ID = {0x53, 0x59, 0x4E, 0x54, 0x48}; // "SYNTH"

    final List<String> calls = new ArrayList<>();
    final List<byte[]> transmitted = new ArrayList<>();
    final List<String> refused = new ArrayList<>();
    /** When > 0 the ECU response is delivered as several messages of this size. */
    int responseChunk = 0;
    /** When true the ECU does not answer (the echo still appears). */
    boolean ecuSilent = false;
    /** When true the last byte (checksum) of ECU responses is corrupted. */
    boolean corruptChecksum = false;

    private final LinkedBlockingQueue<PassThruMsg> rx = new LinkedBlockingQueue<>();
    private final int[] config = new int[0x40];
    private boolean open;
    private boolean connected;
    private int nextFilterId = 100;
    private final List<Integer> filters = new ArrayList<>();
    private String lastError = "";
    private long clockUs = 1000;

    static int memory(int address) {
        return (address ^ (address >> 8) ^ 0x5A) & 0xFF;
    }

    private int fail(int status, String text) {
        lastError = text;
        return status;
    }

    @Override
    public int passThruOpen(String name, int[] deviceId) {
        calls.add("Open");
        if (open) return fail(J2534Status.ERR_DEVICE_IN_USE, "already open");
        open = true;
        deviceId[0] = DEVICE_ID;
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public int passThruClose(int deviceId) {
        calls.add("Close");
        if (!open || deviceId != DEVICE_ID) return fail(J2534Status.ERR_INVALID_DEVICE_ID, "bad device");
        open = false;
        connected = false;
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public int passThruConnect(int deviceId, int protocolId, int flags, int baudRate, int[] channelId) {
        calls.add(String.format("Connect(protocol=%s, flags=0x%04X, baud=%d)", J2534Protocol.INSTANCE.name(protocolId), flags, baudRate));
        if (!open || deviceId != DEVICE_ID) return fail(J2534Status.ERR_INVALID_DEVICE_ID, "bad device");
        if (protocolId != J2534Protocol.ISO9141) return fail(J2534Status.ERR_NOT_SUPPORTED, "only ISO9141");
        if (connected) return fail(J2534Status.ERR_CHANNEL_IN_USE, "channel in use");
        connected = true;
        channelId[0] = CHANNEL_ID;
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public int passThruDisconnect(int channelId) {
        calls.add("Disconnect");
        if (!connected || channelId != CHANNEL_ID) return fail(J2534Status.ERR_INVALID_CHANNEL_ID, "bad channel");
        connected = false;
        filters.clear();
        rx.clear();
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public int passThruReadMsgs(int channelId, PassThruMsg[] msgs, int[] numMsgs, int timeoutMs) {
        if (!connected || channelId != CHANNEL_ID) return fail(J2534Status.ERR_INVALID_CHANNEL_ID, "bad channel");
        final int wanted = numMsgs[0];
        int got = 0;
        final long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        try {
            while (got < wanted) {
                final long waitNs = deadline - System.nanoTime();
                final PassThruMsg m = waitNs > 0 ? rx.poll(waitNs, TimeUnit.NANOSECONDS) : rx.poll();
                if (m == null) break;
                if (filters.isEmpty()) continue; // no pass filter: nothing is delivered
                msgs[got++] = m;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        numMsgs[0] = got;
        if (got == wanted) return J2534Status.STATUS_NOERROR;
        return timeoutMs == 0 && got == 0
                ? fail(J2534Status.ERR_BUFFER_EMPTY, "buffer empty")
                : fail(J2534Status.ERR_TIMEOUT, "timeout");
    }

    @Override
    public int passThruWriteMsgs(int channelId, PassThruMsg[] msgs, int[] numMsgs, int timeoutMs) {
        if (!connected || channelId != CHANNEL_ID) return fail(J2534Status.ERR_INVALID_CHANNEL_ID, "bad channel");
        final byte[] frame = msgs[0].data.clone();
        calls.add(String.format("WriteMsgs(len=%d, txFlags=0x%X, timeout=%d)", frame.length, msgs[0].txFlags, timeoutMs));
        final String reason = policy(frame);
        if (reason != null) {
            refused.add(reason + ": " + hex(frame));
            numMsgs[0] = 0;
            return fail(J2534Status.ERR_INVALID_MSG, "transmit refused by read-only policy: " + reason);
        }
        transmitted.add(frame);
        if (config[J2534Config.LOOPBACK] == 1) queue(frame, J2534RxStatus.TX_MSG_TYPE);
        if (!ecuSilent) {
            final byte[] response = ecu(frame);
            if (corruptChecksum) response[response.length - 1] ^= 0x55;
            if (responseChunk <= 0) {
                queue(response, 0);
            } else {
                for (int i = 0; i < response.length; i += responseChunk) {
                    queue(java.util.Arrays.copyOfRange(response, i, Math.min(response.length, i + responseChunk)), 0);
                }
            }
        }
        numMsgs[0] = 1;
        return J2534Status.STATUS_NOERROR;
    }

    /** Null when the frame may be sent. */
    private static String policy(byte[] f) {
        if (f.length < 6) return "too short for SSM";
        if ((f[0] & 0xFF) != 0x80 || f[1] != 0x10 || (f[2] & 0xFF) != 0xF0) return "not an SSM frame to ECU 0x10";
        if ((f[3] & 0xFF) != f.length - 5) return "length byte mismatch";
        if (checksum(f) != f[f.length - 1]) return "bad checksum";
        final int cmd = f[4] & 0xFF;
        if (cmd == 0xBF) return f.length == 6 ? null : "malformed init";
        if (cmd == 0xA8) {
            if (f[5] != 0x00) return "continuous (fast poll) read not allowed";
            return (f.length - 7) % 3 == 0 && f.length > 7 ? null : "malformed address read";
        }
        return String.format("SSM command 0x%02X is not read-only", cmd);
    }

    private static byte[] ecu(byte[] request) {
        final byte[] data;
        if ((request[4] & 0xFF) == 0xBF) {
            data = new byte[57];
            data[0] = (byte) 0xFF;
            data[1] = (byte) 0xA2;
            data[2] = 0x10;
            data[3] = 0x11;
            System.arraycopy(ROM_ID, 0, data, 4, ROM_ID.length);
            for (int i = 9; i < data.length; i++) data[i] = (byte) (i * 7);
        } else {
            final int n = (request.length - 7) / 3;
            data = new byte[1 + n];
            data[0] = (byte) 0xE8;
            for (int i = 0; i < n; i++) {
                final int addr = ((request[6 + i * 3] & 0xFF) << 16) | ((request[7 + i * 3] & 0xFF) << 8) | (request[8 + i * 3] & 0xFF);
                data[1 + i] = (byte) memory(addr);
            }
        }
        final byte[] frame = new byte[data.length + 5];
        frame[0] = (byte) 0x80;
        frame[1] = (byte) 0xF0;
        frame[2] = 0x10;
        frame[3] = (byte) data.length;
        System.arraycopy(data, 0, frame, 4, data.length);
        frame[frame.length - 1] = checksum(frame);
        return frame;
    }

    private static byte checksum(byte[] frame) {
        int sum = 0;
        for (int i = 0; i < frame.length - 1; i++) sum += frame[i] & 0xFF;
        return (byte) sum;
    }

    private void queue(byte[] data, int rxStatus) {
        final PassThruMsg m = new PassThruMsg();
        m.protocolId = J2534Protocol.ISO9141;
        m.rxStatus = rxStatus;
        m.timestampUs = clockUs += 500;
        m.data = data;
        rx.add(m);
    }

    @Override
    public int passThruStartPeriodicMsg(int channelId, PassThruMsg msg, int[] msgId, int timeIntervalMs) {
        calls.add("StartPeriodicMsg");
        return fail(J2534Status.ERR_NOT_SUPPORTED, "periodic messages not supported");
    }

    @Override
    public int passThruStopPeriodicMsg(int channelId, int msgId) {
        return fail(J2534Status.ERR_NOT_SUPPORTED, "periodic messages not supported");
    }

    @Override
    public int passThruStartMsgFilter(int channelId, int filterType, PassThruMsg mask, PassThruMsg pattern,
            PassThruMsg flowControl, int[] filterId) {
        calls.add(String.format("StartMsgFilter(type=%d, mask=%s, pattern=%s, flow=%s)", filterType,
                hex(mask.data), hex(pattern.data), flowControl == null ? "null" : hex(flowControl.data)));
        if (!connected || channelId != CHANNEL_ID) return fail(J2534Status.ERR_INVALID_CHANNEL_ID, "bad channel");
        filterId[0] = nextFilterId++;
        filters.add(filterId[0]);
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public int passThruStopMsgFilter(int channelId, int filterId) {
        calls.add("StopMsgFilter(" + filterId + ")");
        return filters.remove(Integer.valueOf(filterId)) ? J2534Status.STATUS_NOERROR
                : fail(J2534Status.ERR_INVALID_FILTER_ID, "bad filter");
    }

    @Override
    public int passThruSetProgrammingVoltage(int deviceId, int pinNumber, int voltage) {
        calls.add("SetProgrammingVoltage");
        return fail(J2534Status.ERR_NOT_SUPPORTED, "programming voltage is refused");
    }

    @Override
    public int passThruReadVersion(int deviceId, PassThruVersion version) {
        calls.add("ReadVersion");
        version.firmwareVersion = "synthetic-fw";
        version.dllVersion = "romlogger-jvm";
        version.apiVersion = "04.04";
        return J2534Status.STATUS_NOERROR;
    }

    @Override
    public String passThruGetLastError() {
        return lastError;
    }

    @Override
    public int passThruIoctl(int id, int ioctlId, Object input, Object output) {
        switch (ioctlId) {
            case J2534Ioctl.SET_CONFIG: {
                final StringBuilder sb = new StringBuilder("Ioctl(SET_CONFIG");
                for (SConfig c : (SConfig[]) input) {
                    config[c.parameter] = c.value;
                    sb.append(String.format(", 0x%02X=%d", c.parameter, c.value));
                }
                calls.add(sb.append(")").toString());
                return J2534Status.STATUS_NOERROR;
            }
            case J2534Ioctl.GET_CONFIG:
                for (SConfig c : (SConfig[]) input) c.value = config[c.parameter];
                calls.add("Ioctl(GET_CONFIG)");
                return J2534Status.STATUS_NOERROR;
            case J2534Ioctl.CLEAR_TX_BUFFER:
                calls.add("Ioctl(CLEAR_TX_BUFFER)");
                return J2534Status.STATUS_NOERROR;
            case J2534Ioctl.CLEAR_RX_BUFFER:
                calls.add("Ioctl(CLEAR_RX_BUFFER)");
                rx.clear();
                return J2534Status.STATUS_NOERROR;
            case J2534Ioctl.READ_VBATT:
                calls.add("Ioctl(READ_VBATT)");
                ((int[]) output)[0] = 12345;
                return J2534Status.STATUS_NOERROR;
            default:
                calls.add("Ioctl(0x" + Integer.toHexString(ioctlId) + ")");
                return fail(J2534Status.ERR_NOT_SUPPORTED, "ioctl not supported");
        }
    }

    static String hex(byte[] bytes) {
        final StringBuilder sb = new StringBuilder();
        for (byte b : bytes) sb.append(String.format("%02X", b));
        return sb.toString();
    }
}
