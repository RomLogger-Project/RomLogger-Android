// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.awt.GraphicsEnvironment;
import java.awt.HeadlessException;
import java.util.ArrayList;
import java.util.Collection;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;

import com.romraider.io.connection.ConnectionManager;
import com.romraider.io.j2534.api.J2534Exception;
import com.romraider.io.j2534.api.J2534TransportFactory;
import com.romraider.io.protocol.ssm.iso9141.SSMProtocol;
import com.romraider.logger.ecu.comms.io.connection.LoggerConnection;
import com.romraider.logger.ecu.comms.io.connection.SSMLoggerConnection;
import com.romraider.logger.ecu.comms.manager.PollingStateImpl;
import com.romraider.logger.ecu.comms.query.EcuInit;
import com.romraider.logger.ecu.comms.query.EcuQuery;
import com.romraider.util.SettingsManager;

/**
 * Level 2 (desktop JVM only): RomRaider's logger-side SSMLoggerConnection, created the way
 * RomRaider does (Settings -> ProtocolFactory / J2534TransportFactory reflection), over our
 * PassThruApi. Needs java.desktop classes and ./i18n in the working directory.
 */
public class Level2RomRaiderLoggerConnectionTest {
    private SyntheticSsmPassThru api;
    private LoggerConnection connection;

    /** RomRaider's Settings constructor asks the AWT toolkit for the screen size. */
    @Test
    public void settingsCannotBeCreatedWithoutADisplay() {
        Assume.assumeTrue(GraphicsEnvironment.isHeadless());
        try {
            SettingsManager.setTesting(true);
            fail("expected HeadlessException");
        } catch (HeadlessException expected) {
            System.out.println("[level2] headless JVM: new Settings() -> HeadlessException (level-2 run tests skipped)");
        }
    }

    @Before
    public void setUp() {
        if (GraphicsEnvironment.isHeadless()) return;
        // Default Settings (logger protocol SSM, transport ISO9141) without settings.xml or dialogs.
        SettingsManager.setTesting(true);
        api = new SyntheticSsmPassThru();
        PassThruBinding.install(api);
        final ConnectionManager manager = J2534TransportFactory.getManager(
                SettingsManager.getSettings().getTransportProtocol(),
                new SSMProtocol().getDefaultConnectionProperties(),
                "op20pt32.dll (ignored)");
        connection = new SSMLoggerConnection(manager);
    }

    @After
    public void tearDown() {
        if (connection != null) connection.close();
        PassThruBinding.install(null);
    }

    @Test
    public void loggerConnectionInitAndAddressRead() {
        Assume.assumeFalse(GraphicsEnvironment.isHeadless());
        final EcuInit[] init = new EcuInit[1];
        connection.ecuInit(ecuInit -> init[0] = ecuInit, SsmReferenceClient.ECU);
        assertEquals("53594E5448", init[0].getEcuId());

        final AddressQuery a = new AddressQuery(0x000008);
        final AddressQuery b = new AddressQuery(0x00001C, 0x00001D);
        final Collection<EcuQuery> queries = new ArrayList<>();
        queries.add(a);
        queries.add(b);
        connection.sendAddressReads(queries, SsmReferenceClient.ECU, new PollingStateImpl());
        assertArrayEquals(new byte[] {(byte) SyntheticSsmPassThru.memory(0x000008)}, a.rawResponse());
        assertEquals(2, b.rawResponse().length);
        System.out.println("[level2] SSMLoggerConnection: ROM ID " + init[0].getEcuId()
                + ", frames sent " + api.transmitted.size());
        assertEquals(2, api.transmitted.size());
    }

    @Test
    public void loggerConnectionEcuResetIsRefused() {
        Assume.assumeFalse(GraphicsEnvironment.isHeadless());
        try {
            connection.ecuReset(SsmReferenceClient.ECU, 0x40);
            fail("expected refusal");
        } catch (J2534Exception expected) {
            assertTrue(expected.getMessage().contains("ERR_INVALID_MSG"));
        }
        assertTrue(api.transmitted.isEmpty());
    }
}
