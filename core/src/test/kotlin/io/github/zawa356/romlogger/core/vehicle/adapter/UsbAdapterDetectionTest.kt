package io.github.zawa356.romlogger.core.vehicle.adapter

import io.github.zawa356.romlogger.core.vehicle.adapter.UsbEndpointDescriptor.Companion.TYPE_BULK
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbEndpointDescriptor.Companion.TYPE_INTERRUPT
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor.Companion.CLASS_CDC_COMM
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor.Companion.CLASS_CDC_DATA
import io.github.zawa356.romlogger.core.vehicle.adapter.UsbInterfaceDescriptor.Companion.CLASS_VENDOR_SPECIFIC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Self-made descriptor fixtures. The OpenPort layout follows the publicly described
 * CDC-ACM shape (comm IF with interrupt IN 0x81, data IF with bulk OUT 0x02 / IN 0x82,
 * 64 bytes); it is not a dump of the owner's device, which is still to be taken.
 */
class UsbAdapterDetectionTest {
    private val openPortLike = UsbDeviceDescriptor(
        0x0403, 0xCC4D,
        listOf(
            UsbInterfaceDescriptor(0, CLASS_CDC_COMM, 0x02, listOf(UsbEndpointDescriptor(0x81, TYPE_INTERRUPT, 16))),
            UsbInterfaceDescriptor(1, CLASS_CDC_DATA, 0x00, listOf(
                UsbEndpointDescriptor(0x02, TYPE_BULK, 64), UsbEndpointDescriptor(0x82, TYPE_BULK, 64),
            )),
        ),
    )

    private val ftdiKklLike = UsbDeviceDescriptor(
        0x0403, 0x6001,
        listOf(UsbInterfaceDescriptor(0, CLASS_VENDOR_SPECIFIC, 0xFF, listOf(
            UsbEndpointDescriptor(0x81, TYPE_BULK, 64), UsbEndpointDescriptor(0x02, TYPE_BULK, 64),
        ))),
    )

    @Test
    fun selectsCdcDataInterfaceForOpenPortLayout() {
        val p = assertIs<BulkPipeProbe.Found>(BulkPipeSelector.select(openPortLike))
        assertEquals(1, p.selection.interfaceId)
        assertEquals(0x82, p.selection.inEndpoint.address)
        assertEquals(0x02, p.selection.outEndpoint.address)
        assertEquals(64, p.selection.maxPacketSize)
    }

    @Test
    fun selectsSingleVendorInterfaceForFtdiLayout() {
        val p = assertIs<BulkPipeProbe.Found>(BulkPipeSelector.select(ftdiKklLike))
        assertEquals(0, p.selection.interfaceId)
    }

    @Test
    fun rejectsMissingOrAmbiguousPipes() {
        assertIs<BulkPipeProbe.Rejected>(BulkPipeSelector.select(openPortLike.copy(interfaces = emptyList())))
        val onlyIn = openPortLike.copy(interfaces = listOf(
            UsbInterfaceDescriptor(1, CLASS_CDC_DATA, 0, listOf(UsbEndpointDescriptor(0x82, TYPE_BULK, 64))),
        ))
        assertIs<BulkPipeProbe.Rejected>(BulkPipeSelector.select(onlyIn))
        val twoVendor = ftdiKklLike.copy(interfaces = ftdiKklLike.interfaces + ftdiKklLike.interfaces[0].copy(id = 1))
        assertIs<BulkPipeProbe.Rejected>(BulkPipeSelector.select(twoVendor))
        val zeroPacket = ftdiKklLike.copy(interfaces = listOf(ftdiKklLike.interfaces[0].copy(endpoints = listOf(
            UsbEndpointDescriptor(0x81, TYPE_BULK, 0), UsbEndpointDescriptor(0x02, TYPE_BULK, 64),
        ))))
        assertIs<BulkPipeProbe.Rejected>(BulkPipeSelector.select(zeroPacket))
    }

    @Test
    fun assessmentOrder() {
        assertEquals(VehicleLinkAssessment.NoDevice, VehicleLinkAssessor.assess(null, false))
        assertIs<VehicleLinkAssessment.UnknownDevice>(
            VehicleLinkAssessor.assess(openPortLike.copy(vendorId = 0x1234), true))
        assertEquals(VehicleLinkAssessment.PermissionRequired(VehicleAdapterKind.OPENPORT2),
            VehicleLinkAssessor.assess(openPortLike, false))
        val ok = assertIs<VehicleLinkAssessment.TransportUnsupported>(VehicleLinkAssessor.assess(openPortLike, true))
        assertEquals(VehicleAdapterKind.OPENPORT2, ok.kind)
        assertIs<VehicleLinkAssessment.NoUsablePipe>(
            VehicleLinkAssessor.assess(openPortLike.copy(interfaces = emptyList()), true))
        assertEquals(VehicleAdapterKind.KKL_FTDI,
            assertIs<VehicleLinkAssessment.TransportUnsupported>(VehicleLinkAssessor.assess(ftdiKklLike, true)).kind)
    }

    @Test
    fun layoutSummaryHasNoSerialAndShowsEndpoints() {
        val s = openPortLike.layoutSummary()
        assertTrue(s.startsWith("0403:cc4d ["), s)
        assertTrue("82/bulk/64" in s && "81/intr/16" in s, s)
        assertFalse(s.contains("serial", ignoreCase = true))
    }
}
