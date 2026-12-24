// SPDX-License-Identifier: GPL-2.0-or-later
// Copyright (c) 2026 zawa356
package io.github.zawa356.romlogger.j2534.romraider;

import java.util.Collection;

import com.romraider.io.connection.ConnectionManager;
import com.romraider.io.connection.ConnectionProperties;
import com.romraider.io.j2534.api.J2534ConnectionISO9141;
import com.romraider.io.protocol.ssm.iso9141.SSMLoggerProtocol;
import com.romraider.logger.ecu.comms.io.protocol.LoggerProtocol;
import com.romraider.logger.ecu.comms.manager.PollingState;
import com.romraider.logger.ecu.comms.manager.PollingStateImpl;
import com.romraider.logger.ecu.comms.query.EcuInit;
import com.romraider.logger.ecu.comms.query.EcuQuery;
import com.romraider.logger.ecu.definition.Module;

import io.github.zawa356.romlogger.j2534.api.PassThruApi;

/**
 * Small reference client (level 1): drives RomRaider's unmodified J2534 ISO9141 connection
 * and SSM protocol classes over our {@link PassThruApi}. Read-only: ECU init (0xBF) and
 * single-shot address read (0xA8) only; it has no write/reset entry point on purpose.
 */
public final class SsmReferenceClient implements AutoCloseable {
    /** Subaru SSM engine ECU 0x10, tester 0xF0. */
    public static final Module ECU = new Module("ECU", new byte[] {0x10}, "Engine Control Unit", new byte[] {(byte) 0xF0}, false);

    private final LoggerProtocol protocol = new SSMLoggerProtocol();
    private final ConnectionManager manager;
    private final PollingState pollState = new PollingStateImpl();

    /**
     * Opens device and channel exactly the way RomRaider does (its own connect flags,
     * SET_CONFIG list and pass filter) using RomRaider's SSM default connection properties.
     */
    public SsmReferenceClient(PassThruApi api) {
        PassThruBinding.install(api);
        final ConnectionProperties properties = protocol.getProtocol().getDefaultConnectionProperties();
        // The library name is what RomRaider would hand to JNA; the shim ignores it.
        this.manager = new J2534ConnectionISO9141(properties, "romlogger-passthru");
    }

    public EcuInit ecuInit() {
        final byte[] request = protocol.constructEcuInitRequest(ECU);
        final byte[] response = manager.send(request);
        final byte[] processed = protocol.preprocessResponse(request, response, new PollingStateImpl());
        final EcuInit[] result = new EcuInit[1];
        protocol.processEcuInitResponse(ecuInit -> result[0] = ecuInit, processed);
        return result[0];
    }

    /** One slow-poll (STATE_0) read; results are stored into the queries. */
    public void readAddresses(Collection<EcuQuery> queries) {
        pollState.setCurrentState(PollingState.State.STATE_0);
        pollState.setLastState(PollingState.State.STATE_0);
        final byte[] request = protocol.constructReadAddressRequest(ECU, queries);
        final byte[] response = protocol.constructReadAddressResponse(queries, pollState);
        manager.send(request, response, pollState);
        final byte[] processed = protocol.preprocessResponse(request, response, pollState);
        protocol.processReadAddressResponses(queries, processed, pollState);
    }

    @Override
    public void close() {
        manager.close();
    }
}
