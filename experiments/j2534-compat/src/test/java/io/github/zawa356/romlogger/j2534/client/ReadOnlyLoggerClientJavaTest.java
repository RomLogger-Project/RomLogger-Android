package io.github.zawa356.romlogger.j2534.client;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.github.zawa356.romlogger.core.util.SystemClock;
import io.github.zawa356.romlogger.j2534.api.J2534Status;
import io.github.zawa356.romlogger.j2534.can.VirtualCanBackend;
import io.github.zawa356.romlogger.j2534.can.VirtualCanBus;
import io.github.zawa356.romlogger.j2534.device.PassThruDevice;
import io.github.zawa356.romlogger.j2534.kline.VirtualClock;
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend;
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu;
import io.github.zawa356.romlogger.j2534.obd.VirtualObd2Ecu;
import org.junit.Test;

/**
 * Drives {@link ReadOnlyLoggerClient} from plain Java for both protocols through the same
 * call boundary. SYNTHETIC: virtual K-Line + virtual SSM ECU, virtual CAN bus + virtual
 * OBD-II ECU. No adapter, no vehicle; every value below is invented fixture data.
 */
public class ReadOnlyLoggerClientJavaTest {

    /** The one call boundary used for both protocols. */
    private static ReadOutcome readOne(ReadOnlyLoggerClient client, LoggerProtocol protocol, byte[] request) {
        try (ReadOnlyLoggerClient.Session session = client.open(protocol)) {
            return session.read(request, 1000);
        }
    }

    @Test
    public void ssmOverIso9141OnVirtualKLine() {
        VirtualClock clock = new VirtualClock();
        VirtualSsmEcu ecu = new VirtualSsmEcu();
        VirtualKLineBackend[] last = new VirtualKLineBackend[1];
        PassThruDevice device = new PassThruDevice(name -> last[0] = new VirtualKLineBackend(ecu, clock, clock), clock);
        ReadOnlyLoggerClient client = new ReadOnlyLoggerClient(device);
        LoggerProtocol ssm = new SsmIso9141Protocol();

        ReadOutcome coolant = readOne(client, ssm, SsmIso9141Protocol.readAddressRequest(0x000102));
        assertEquals(ReadOutcome.Kind.VALUE, coolant.kind);
        assertArrayEquals(new byte[] {(byte) 0xE8, 125}, coolant.getPayload()); // synthetic raw 125
        assertFalse(device.isOpen());

        ReadOutcome init = readOne(client, ssm, new byte[] {(byte) 0xBF});
        assertTrue(init.isValue());
        assertEquals((byte) 0xFF, init.getPayload()[0]);

        // An SSM write command (0xB8) is refused by the channel policy; nothing reaches the line.
        int seenByEcu = ecu.getRequests().size();
        ReadOutcome write = readOne(client, ssm, new byte[] {(byte) 0xB8, 0x00, 0x01, 0x02, 0x55});
        assertEquals(ReadOutcome.Kind.REFUSED, write.kind);
        assertEquals(J2534Status.ERR_INVALID_MSG, write.status);
        assertTrue(write.detail, write.detail.contains("transmit policy"));
        assertNull(write.getPayload());
        assertEquals(0, last[0].getTransmitted().size());
        assertEquals(seenByEcu, ecu.getRequests().size());
        assertEquals(1, last[0].getCloseCalls());
        assertFalse(device.isOpen());
    }

    @Test
    public void obdMode01OverIso15765OnVirtualCan() {
        VirtualCanBus bus = new VirtualCanBus();
        VirtualObd2Ecu ecu = new VirtualObd2Ecu(bus);
        try {
            PassThruDevice device = new PassThruDevice(name -> new VirtualCanBackend(bus), SystemClock.INSTANCE);
            ReadOnlyLoggerClient client = new ReadOnlyLoggerClient(device);
            LoggerProtocol obd = new ObdIso15765Protocol();

            ReadOutcome rpm = readOne(client, obd, new byte[] {0x01, 0x0C});
            assertEquals(rpm.toString(), ReadOutcome.Kind.VALUE, rpm.kind);
            assertArrayEquals(new byte[] {0x41, 0x0C, 0x1A, (byte) 0xF8}, rpm.getPayload()); // synthetic 1726 rpm
            assertFalse(device.isOpen());

            // Mode 04 (clear DTCs) is refused with ERR_INVALID_MSG; the ECU never sees it.
            int seenByEcu = ecu.getRequests().size();
            ReadOutcome clear = readOne(client, obd, new byte[] {0x04});
            assertEquals(ReadOutcome.Kind.REFUSED, clear.kind);
            assertEquals(J2534Status.ERR_INVALID_MSG, clear.status);
            assertNull(clear.getPayload());
            Thread.sleep(100); // give a wrongly sent frame time to arrive before asserting absence
            assertEquals(seenByEcu, ecu.getRequests().size());
            assertFalse(device.isOpen());

            // The refusal did not poison anything: the next read works.
            assertTrue(readOne(client, obd, new byte[] {0x01, 0x0D}).isValue());
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        } finally {
            ecu.close();
        }
    }
}
