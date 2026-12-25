package io.github.zawa356.romlogger.j2534;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import io.github.zawa356.romlogger.core.vehicle.ssm.SsmRequests;
import io.github.zawa356.romlogger.j2534.api.J2534Config;
import io.github.zawa356.romlogger.j2534.api.J2534ConnectFlags;
import io.github.zawa356.romlogger.j2534.api.J2534Filter;
import io.github.zawa356.romlogger.j2534.api.J2534Ioctl;
import io.github.zawa356.romlogger.j2534.api.J2534Protocol;
import io.github.zawa356.romlogger.j2534.api.J2534RxStatus;
import io.github.zawa356.romlogger.j2534.api.J2534Status;
import io.github.zawa356.romlogger.j2534.api.PassThruApi;
import io.github.zawa356.romlogger.j2534.api.PassThruMsg;
import io.github.zawa356.romlogger.j2534.api.PassThruVersion;
import io.github.zawa356.romlogger.j2534.api.SConfig;
import io.github.zawa356.romlogger.j2534.device.PassThruDevice;
import io.github.zawa356.romlogger.j2534.kline.VirtualClock;
import io.github.zawa356.romlogger.j2534.kline.VirtualKLineBackend;
import io.github.zawa356.romlogger.j2534.kline.VirtualSsmEcu;
import org.junit.Test;

/**
 * Proves the J2534 JVM API is usable from plain Java in the style of a JNA/DLL client
 * (RomRaider-like call order): out-parameters as int[1], constants as static fields,
 * mutable PassThruMsg structs. SYNTHETIC: virtual K-line + virtual SSM ECU only.
 */
public class JavaCallabilityTest {

    @Test
    public void ssmInitAndReadFromJava() {
        VirtualClock clock = new VirtualClock();
        VirtualSsmEcu ecu = new VirtualSsmEcu();
        VirtualKLineBackend backend = new VirtualKLineBackend(ecu, clock, clock);
        PassThruApi api = new PassThruDevice(name -> backend, clock);

        int[] deviceId = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruOpen(null, deviceId));

        PassThruVersion version = new PassThruVersion();
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruReadVersion(deviceId[0], version));
        assertEquals("04.04", version.apiVersion);

        int[] channelId = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruConnect(deviceId[0], J2534Protocol.ISO9141,
                J2534ConnectFlags.ISO9141_NO_CHECKSUM, 4800, channelId));
        int ch = channelId[0];

        SConfig[] cfg = {
            new SConfig(J2534Config.P1_MAX, 2), new SConfig(J2534Config.P3_MIN, 0),
            new SConfig(J2534Config.P4_MIN, 0), new SConfig(J2534Config.LOOPBACK, 1),
        };
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruIoctl(ch, J2534Ioctl.SET_CONFIG, cfg, null));

        PassThruMsg mask = new PassThruMsg(J2534Protocol.ISO9141);
        mask.data = new byte[] {0};
        PassThruMsg pattern = new PassThruMsg(J2534Protocol.ISO9141);
        pattern.data = new byte[] {0};
        int[] filterId = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR,
                api.passThruStartMsgFilter(ch, J2534Filter.PASS_FILTER, mask, pattern, null, filterId));

        PassThruMsg request = new PassThruMsg(J2534Protocol.ISO9141);
        request.data = SsmRequests.INSTANCE.init(io.github.zawa356.romlogger.core.vehicle.ssm.SsmModule.ENGINE).toBytes();
        int[] num = {1};
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruWriteMsgs(ch, new PassThruMsg[] {request}, num, 100));
        assertEquals(1, num[0]);

        // RomRaider-style: read until a non-echo message arrives.
        PassThruMsg answer = null;
        for (int i = 0; i < 5 && answer == null; i++) {
            PassThruMsg[] slot = new PassThruMsg[1];
            int[] n = {1};
            api.passThruReadMsgs(ch, slot, n, 500);
            if (n[0] == 1 && (slot[0].rxStatus & J2534RxStatus.TX_MSG_TYPE) == 0) answer = slot[0];
        }
        assertNotNull(answer);
        assertEquals((byte) 0xFF, answer.data[4]);

        // A write command is refused and never reaches the virtual line.
        PassThruMsg write = new PassThruMsg(J2534Protocol.ISO9141);
        write.data = new byte[] {(byte) 0x80, 0x10, (byte) 0xF0, 0x05, (byte) 0xB0, 0x00, 0x01, 0x00, 0x00, 0x36};
        int[] wn = {1};
        assertEquals(J2534Status.ERR_INVALID_MSG, api.passThruWriteMsgs(ch, new PassThruMsg[] {write}, wn, 100));
        assertEquals(0, wn[0]);
        assertEquals(1, backend.getTransmitted().size());
        assertTrue(api.passThruGetLastError().contains("transmit policy"));

        assertEquals(J2534Status.ERR_NOT_SUPPORTED, api.passThruSetProgrammingVoltage(deviceId[0], 12, 18000));

        int[] mv = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruIoctl(deviceId[0], J2534Ioctl.READ_VBATT, null, mv));
        assertEquals(12000, mv[0]);

        assertEquals(J2534Status.STATUS_NOERROR, api.passThruDisconnect(ch));
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruClose(deviceId[0]));
        assertEquals(1, backend.getCloseCalls());
        assertFalse(((PassThruDevice) api).isOpen());
    }

    /**
     * DOCUMENTED DIFFERENCE (api-compat-s2.md): a native J2534 DLL answers a NULL pointer
     * with ERR_NULL_PARAMETER. This JVM interface declares its array/holder parameters
     * non-null, so a Java caller passing null gets a NullPointerException before the
     * implementation runs. Only empty arrays and null array slots map to ERR_NULL_PARAMETER.
     */
    @Test
    public void nullHolderFromJavaThrowsInsteadOfErrNullParameter() {
        VirtualClock clock = new VirtualClock();
        VirtualKLineBackend backend = new VirtualKLineBackend(new VirtualSsmEcu(), clock, clock);
        PassThruDevice device = new PassThruDevice(name -> backend, clock);
        PassThruApi api = device;

        assertThrows(NullPointerException.class, () -> api.passThruOpen(null, null));
        assertFalse(device.isOpen());
        assertEquals(0, backend.getOpenCalls());
        assertEquals(J2534Status.ERR_NULL_PARAMETER, api.passThruOpen(null, new int[0]));

        int[] deviceId = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruOpen(null, deviceId));
        int[] channelId = new int[1];
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruConnect(deviceId[0], J2534Protocol.ISO9141,
                J2534ConnectFlags.ISO9141_NO_CHECKSUM, 4800, channelId));
        int[] n = {1};
        assertEquals(J2534Status.ERR_NULL_PARAMETER,
                api.passThruWriteMsgs(channelId[0], new PassThruMsg[] {null}, n, 100));
        assertEquals(0, n[0]);
        assertEquals(0, backend.getTransmitted().size());
        assertEquals(J2534Status.STATUS_NOERROR, api.passThruClose(deviceId[0]));
    }
}
