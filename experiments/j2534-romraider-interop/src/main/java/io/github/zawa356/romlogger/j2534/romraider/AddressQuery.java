// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import com.romraider.logger.ecu.comms.query.EcuQuery;
import com.romraider.logger.ecu.definition.LoggerData;

/**
 * Smallest possible implementation of RomRaider's {@code EcuQuery}: one or more 3-byte SSM
 * addresses and the raw bytes read from them. No logger definition / conversion attached.
 */
public final class AddressQuery implements EcuQuery {
    private final int[] addresses;
    private byte[] response;

    public AddressQuery(int... addresses) {
        if (addresses.length == 0) throw new IllegalArgumentException("addresses");
        this.addresses = addresses.clone();
    }

    @Override
    public String[] getAddresses() {
        final String[] out = new String[addresses.length];
        for (int i = 0; i < addresses.length; i++) out[i] = String.format("0x%06X", addresses[i]);
        return out;
    }

    @Override
    public byte[] getBytes() {
        final byte[] out = new byte[addresses.length * 3];
        for (int i = 0; i < addresses.length; i++) {
            out[i * 3] = (byte) (addresses[i] >> 16);
            out[i * 3 + 1] = (byte) (addresses[i] >> 8);
            out[i * 3 + 2] = (byte) addresses[i];
        }
        return out;
    }

    @Override
    public String getHex() {
        final StringBuilder sb = new StringBuilder();
        for (byte b : getBytes()) sb.append(String.format("%02X", b));
        return sb.toString();
    }

    @Override
    public void setResponse(byte[] bytes) {
        this.response = bytes;
    }

    /** Raw bytes, or null while nothing was read (a missing value is never turned into 0). */
    public byte[] rawResponse() {
        return response == null ? null : response.clone();
    }

    @Override
    public LoggerData getLoggerData() {
        return null;
    }

    @Override
    public double getResponse() {
        if (response == null) throw new IllegalStateException("no response yet");
        long v = 0;
        for (byte b : response) v = (v << 8) | (b & 0xFF);
        return v;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof AddressQuery && java.util.Arrays.equals(addresses, ((AddressQuery) o).addresses);
    }

    @Override
    public int hashCode() {
        return java.util.Arrays.hashCode(addresses);
    }
}
