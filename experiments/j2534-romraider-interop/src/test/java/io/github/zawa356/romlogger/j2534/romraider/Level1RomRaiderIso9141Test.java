// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.romraider.io.connection.ConnectionManager;
import com.romraider.io.j2534.api.ConfigItem;
import com.romraider.io.j2534.api.J2534ConnectionISO9141;
import com.romraider.io.j2534.api.J2534Exception;
import com.romraider.io.j2534.api.J2534Impl;
import com.romraider.io.protocol.ssm.iso9141.SSMLoggerProtocol;
import com.romraider.logger.ecu.comms.query.EcuInit;
import com.romraider.logger.ecu.comms.query.EcuQuery;
import com.romraider.logger.ecu.exception.InvalidResponseException;

import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.api.J2534Protocol;

/**
 * Level 1: RomRaider's unmodified J2534ConnectionISO9141 + SSM (ISO9141) protocol classes
 * running over our PassThruApi through the adapter, against a synthetic ECU.
 */
public class Level1RomRaiderIso9141Test {
    private SyntheticSsmPassThru api;

    @Before
    public void setUp() {
        api = new SyntheticSsmPassThru();
    }

    @After
    public void tearDown() {
        PassThruBinding.install(null);
    }

    @Test
    public void romRaiderOpensAndConfiguresIso9141ExactlyLikeThis() {
        final SsmReferenceClient client = new SsmReferenceClient(api);
        final List<String> expectedOpen = Arrays.asList(
                "Open",
                "ReadVersion",
                "Connect(protocol=ISO9141, flags=0x0200, baud=4800)",
                // P1_MAX=1, P3_MIN=1, P4_MIN=0, LOOPBACK=1, DATA_BITS=0 (8 bit), PARITY=0 (none)
                "Ioctl(SET_CONFIG, 0x07=1, 0x0A=1, 0x0C=0, 0x03=1, 0x20=0, 0x16=0)",
                "StartMsgFilter(type=1, mask=00, pattern=00, flow=null)",
                "Ioctl(CLEAR_TX_BUFFER)",
                "Ioctl(CLEAR_RX_BUFFER)");
        System.out.println("[level1] open sequence: " + api.calls);
        assertEquals(expectedOpen, api.calls);

        api.calls.clear();
        client.close();
        System.out.println("[level1] close sequence: " + api.calls);
        assertEquals(Arrays.asList("StopMsgFilter(100)", "Disconnect", "Close"), api.calls);
    }

    @Test
    public void ecuInitReturnsSyntheticRomId() {
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            final EcuInit init = client.ecuInit();
            System.out.println("[level1] ECU init -> ROM ID " + init.getEcuId()
                    + ", " + init.getEcuInitBytes().length + " init bytes");
            assertEquals("53594E5448", init.getEcuId());
            assertEquals("8010F001BF40", SyntheticSsmPassThru.hex(api.transmitted.get(0)));
            assertEquals(1, api.transmitted.size());
        }
    }

    @Test
    public void addressReadReturnsSyntheticMemory() {
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            final AddressQuery single = new AddressQuery(0x000008);
            final AddressQuery twoBytes = new AddressQuery(0x00000E, 0x00000F);
            final AddressQuery ram = new AddressQuery(0xFF6B49);
            client.readAddresses(Arrays.<EcuQuery>asList(single, twoBytes, ram));
            System.out.println("[level1] A8 request " + SyntheticSsmPassThru.hex(api.transmitted.get(0)));
            assertArrayEquals(new byte[] {(byte) SyntheticSsmPassThru.memory(0x000008)}, single.rawResponse());
            assertArrayEquals(new byte[] {
                    (byte) SyntheticSsmPassThru.memory(0x00000E),
                    (byte) SyntheticSsmPassThru.memory(0x00000F)}, twoBytes.rawResponse());
            assertArrayEquals(new byte[] {(byte) SyntheticSsmPassThru.memory(0xFF6B49)}, ram.rawResponse());
            // 80 10 F0 len A8 00 <4 x 3 address bytes> cs
            assertEquals("8010F00EA80000000800000E00000FFF6B49" , SyntheticSsmPassThru.hex(api.transmitted.get(0)).substring(0, 36));
        }
    }

    @Test
    public void addressReadToleratesResponseSplitAcrossMessages() {
        api.responseChunk = 3;
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            final AddressQuery q = new AddressQuery(0x000008, 0x000009, 0x00000A);
            client.readAddresses(Arrays.<EcuQuery>asList(q));
            assertEquals(3, q.rawResponse().length);
        }
    }

    @Test
    public void ecuInitNeedsTheResponseInOneMessage() {
        // RomRaider reads "echo + 1 message" for init, so a split response is cut short and
        // rejected by its own validation (not silently accepted).
        api.responseChunk = 3;
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            client.ecuInit();
            fail("expected InvalidResponseException");
        } catch (InvalidResponseException expected) {
            System.out.println("[level1] split init response -> " + expected.getMessage());
        }
    }

    @Test
    public void silentEcuIsATimeoutNotData() {
        api.ecuSilent = true;
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            final AddressQuery q = new AddressQuery(0x000008);
            try {
                client.readAddresses(Arrays.<EcuQuery>asList(q));
                fail("expected J2534Exception");
            } catch (J2534Exception expected) {
                System.out.println("[level1] silent ECU -> " + expected.getMessage());
                assertTrue(expected.getMessage().contains("timeout expired"));
            }
            assertNull("missing value must stay missing", q.rawResponse());
        }
    }

    @Test
    public void corruptedResponseIsRejected() {
        api.corruptChecksum = true;
        try (SsmReferenceClient client = new SsmReferenceClient(api)) {
            final AddressQuery q = new AddressQuery(0x000008);
            try {
                client.readAddresses(Arrays.<EcuQuery>asList(q));
                fail("expected InvalidResponseException");
            } catch (InvalidResponseException expected) {
                assertTrue(expected.getMessage().contains("Invalid checksum"));
            }
            assertNull(q.rawResponse());
        }
    }

    @Test
    public void writeResetAndLineBreakAreRefusedByTheTransmitPolicy() {
        PassThruBinding.install(api);
        final SSMLoggerProtocol protocol = new SSMLoggerProtocol();
        final ConnectionManager manager = new J2534ConnectionISO9141(
                protocol.getProtocol().getDefaultConnectionProperties(), "unused");
        try {
            final byte[] write = protocol.constructWriteAddressRequest(
                    SsmReferenceClient.ECU, new byte[] {0x00, 0x00, 0x6F}, (byte) 0x01);
            final byte[] reset = protocol.constructEcuResetRequest(SsmReferenceClient.ECU, 0x40);
            for (byte[] request : new byte[][] {write, reset}) {
                try {
                    manager.send(request);
                    fail("expected refusal");
                } catch (J2534Exception expected) {
                    assertTrue(expected.getMessage(), expected.getMessage().contains("ERR_INVALID_MSG"));
                }
            }
            // RomRaider's clearLine() transmits 20 zero bytes ("line break"): not SSM, refused.
            try {
                manager.clearLine();
                fail("expected refusal");
            } catch (J2534Exception expected) {
                assertTrue(expected.getMessage().contains("ERR_INVALID_MSG"));
            }
            System.out.println("[level1] refused by policy: " + api.refused);
            assertEquals(3, api.refused.size());
            assertTrue("nothing reached the synthetic ECU", api.transmitted.isEmpty());
        } finally {
            manager.close();
        }
    }

    @Test
    public void shimFailsLoudlyWithoutABinding() {
        PassThruBinding.install(null);
        try {
            new J2534Impl(J2534Impl.Protocol.ISO9141, "unused");
            fail("expected J2534Exception");
        } catch (J2534Exception expected) {
            assertTrue(expected.getMessage().contains("No PassThruApi installed"));
        }
    }

    @Test
    public void adapterMapsVoltageConfigAndErrors() {
        final PassThruJ2534Adapter adapter = new PassThruJ2534Adapter(api, J2534Protocol.ISO9141);
        final int device = adapter.open();
        assertEquals(12.345, adapter.getVbattery(device), 1e-9);
        final int channel = adapter.connect(device, 0, 4800);
        adapter.setConfig(channel, new ConfigItem(J2534Config.P3_MIN, 5));
        assertEquals(5, adapter.getConfig(channel, J2534Config.P3_MIN)[0].value);
        try {
            adapter.connect(device, 0, 4800);
            fail("expected J2534Exception");
        } catch (J2534Exception expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("ERR_CHANNEL_IN_USE"));
        }
        try {
            adapter.fastInit(channel, new byte[] {(byte) 0x81});
            fail("expected J2534Exception");
        } catch (J2534Exception expected) {
            assertTrue(expected.getMessage().contains("ERR_NOT_SUPPORTED"));
        }
        adapter.disconnect(channel);
        adapter.close(device);
    }
}
