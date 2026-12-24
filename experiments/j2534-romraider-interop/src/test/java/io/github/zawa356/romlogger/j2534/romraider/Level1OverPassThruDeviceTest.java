// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.Arrays;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.romraider.io.connection.ConnectionManager;
import com.romraider.io.j2534.api.J2534ConnectionISO9141;
import com.romraider.io.j2534.api.J2534Exception;
import com.romraider.io.protocol.ssm.iso9141.SSMLoggerProtocol;
import com.romraider.logger.ecu.comms.query.EcuInit;
import com.romraider.logger.ecu.comms.query.EcuQuery;

import io.github.zawa356.romlogger.core.util.SystemClock;
import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.device.PassThruDevice;
import io.github.zawa356.romlogger.j2534.kline.Sleeper;
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend;
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu;

/**
 * Level 1 over the real experiment stack: unmodified RomRaider ISO9141/SSM classes ->
 * adapter -> PassThruDevice (J-B device layer) -> VirtualKLineBackend -> VirtualSsmEcu.
 * Real wall-clock time, because the RomRaider-style read loops use System.currentTimeMillis.
 * The backend applies the product SSM read-only allowlist.
 */
public class Level1OverPassThruDeviceTest {
    private VirtualSsmEcu ecu;
    private VirtualKLineBackend backend;
    private PassThruDevice device;

    @Before
    public void setUp() {
        ecu = new VirtualSsmEcu();
        backend = new VirtualKLineBackend(ecu, SystemClock.INSTANCE, Sleeper.SYSTEM);
        device = new PassThruDevice(name -> backend, SystemClock.INSTANCE);
    }

    @After
    public void tearDown() {
        PassThruBinding.install(null);
    }

    @Test
    public void initAndAddressReadThroughDeviceLayer() {
        try (SsmReferenceClient client = new SsmReferenceClient(device)) {
            final EcuInit init = client.ecuInit();
            assertEquals("005E5E5E5E", init.getEcuId());

            final AddressQuery rpm = new AddressQuery(0x000100, 0x000101);
            final AddressQuery coolant = new AddressQuery(0x000102);
            client.readAddresses(Arrays.<EcuQuery>asList(rpm, coolant));
            assertArrayEquals(new byte[] {(byte) (8000 >>> 8), (byte) (8000 & 0xFF)}, rpm.rawResponse());
            assertArrayEquals(new byte[] {125}, coolant.rawResponse());
            assertEquals(2, backend.getTransmitted().size());
            System.out.println("[device] RomRaider over PassThruDevice+VirtualKLineBackend: ROM ID " + init.getEcuId()
                    + ", rpm raw " + (int) rpm.getResponse() + ", coolant raw " + (int) coolant.getResponse()
                    + ", SET_CONFIG accepted without line model: " + backend.getUnmodelledConfig());
            // RomRaider's timing parameters reached the backend.
            assertEquals(Integer.valueOf(1), backend.getUnmodelledConfig().get(J2534Config.P1_MAX));
            assertEquals(Integer.valueOf(1), backend.getUnmodelledConfig().get(J2534Config.P3_MIN));
            // P4_MIN is part of the line model: with RomRaider's 0 the 16-byte read goes out without
            // gaps (34 ms; 109 ms with the default P4_MIN) and is not lost.
            assertNull(backend.getUnmodelledConfig().get(J2534Config.P4_MIN));
            assertEquals(34L, backend.getLastTransmitMs());
            assertEquals(0, backend.getRequestsLostToSlowTransmit());
        }
        assertEquals(1, backend.getChannelCloseCalls());
        assertEquals(1, backend.getCloseCalls());
    }

    @Test
    public void initSurvivesByteWiseDeliveryBecauseTheBackendFramesMessages() {
        ecu.inject(VirtualSsmEcu.Fault.SPLIT_DELIVERY);
        try (SsmReferenceClient client = new SsmReferenceClient(device)) {
            assertEquals("005E5E5E5E", client.ecuInit().getEcuId());
        }
    }

    @Test
    public void silentEcuIsATimeout() {
        ecu.inject(VirtualSsmEcu.Fault.NO_REPLY);
        try (SsmReferenceClient client = new SsmReferenceClient(device)) {
            final AddressQuery q = new AddressQuery(0x000102);
            try {
                client.readAddresses(Arrays.<EcuQuery>asList(q));
                fail("expected J2534Exception");
            } catch (J2534Exception expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("timeout expired"));
            }
            assertNull(q.rawResponse());
        }
    }

    @Test
    public void badChecksumNeverBecomesAValue() {
        ecu.inject(VirtualSsmEcu.Fault.BAD_CHECKSUM);
        try (SsmReferenceClient client = new SsmReferenceClient(device)) {
            final AddressQuery q = new AddressQuery(0x000102);
            try {
                client.readAddresses(Arrays.<EcuQuery>asList(q));
                fail("expected an exception");
            } catch (RuntimeException expected) {
                System.out.println("[device] bad checksum -> " + expected.getClass().getSimpleName() + ": " + expected.getMessage());
            }
            assertNull(q.rawResponse());
        }
    }

    @Test
    public void productAllowlistRefusesRomRaiderWriteResetAndLineBreak() {
        PassThruBinding.install(device);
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
            try {
                manager.clearLine();
                fail("expected refusal");
            } catch (J2534Exception expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("ERR_INVALID_MSG"));
                System.out.println("[device] line break -> " + expected.getMessage());
            }
            assertTrue("nothing reached the line", backend.getTransmitted().isEmpty());
            assertTrue("nothing reached the virtual ECU", ecu.getRequests().isEmpty());
        } finally {
            manager.close();
        }
    }
}
