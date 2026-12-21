package io.github.zawa356.romlogger.j2534.api

/**
 * Numeric identifiers of the SAE J2534-1 (04.04 generation) pass-thru API.
 *
 * Values are the ones every public J2534 client/driver header agrees on (see
 * docs/research/j2534-compat/prior-art.md for the sources that were cross-checked).
 * The standard text itself is not reproduced; only the numbers needed for call
 * compatibility are listed. Java callers use them as `J2534Protocol.ISO9141` etc.
 */
object J2534Protocol {
    const val J1850VPW = 0x01
    const val J1850PWM = 0x02
    const val ISO9141 = 0x03
    const val ISO14230 = 0x04
    const val CAN = 0x05
    const val ISO15765 = 0x06
    const val SCI_A_ENGINE = 0x07
    const val SCI_A_TRANS = 0x08
    const val SCI_B_ENGINE = 0x09
    const val SCI_B_TRANS = 0x0A

    fun name(id: Int): String = when (id) {
        J1850VPW -> "J1850VPW"
        J1850PWM -> "J1850PWM"
        ISO9141 -> "ISO9141"
        ISO14230 -> "ISO14230"
        CAN -> "CAN"
        ISO15765 -> "ISO15765"
        SCI_A_ENGINE -> "SCI_A_ENGINE"
        SCI_A_TRANS -> "SCI_A_TRANS"
        SCI_B_ENGINE -> "SCI_B_ENGINE"
        SCI_B_TRANS -> "SCI_B_TRANS"
        else -> "0x%X".format(id)
    }
}

/** Return codes of every PassThru* call. */
object J2534Status {
    const val STATUS_NOERROR = 0x00
    const val ERR_NOT_SUPPORTED = 0x01
    const val ERR_INVALID_CHANNEL_ID = 0x02
    const val ERR_INVALID_PROTOCOL_ID = 0x03
    const val ERR_NULL_PARAMETER = 0x04
    const val ERR_INVALID_IOCTL_VALUE = 0x05
    const val ERR_INVALID_FLAGS = 0x06
    const val ERR_FAILED = 0x07
    const val ERR_DEVICE_NOT_CONNECTED = 0x08
    const val ERR_TIMEOUT = 0x09
    const val ERR_INVALID_MSG = 0x0A
    const val ERR_INVALID_TIME_INTERVAL = 0x0B
    const val ERR_EXCEEDED_LIMIT = 0x0C
    const val ERR_INVALID_MSG_ID = 0x0D
    const val ERR_DEVICE_IN_USE = 0x0E
    const val ERR_INVALID_IOCTL_ID = 0x0F
    const val ERR_BUFFER_EMPTY = 0x10
    const val ERR_BUFFER_FULL = 0x11
    const val ERR_BUFFER_OVERFLOW = 0x12
    const val ERR_PIN_INVALID = 0x13
    const val ERR_CHANNEL_IN_USE = 0x14
    const val ERR_MSG_PROTOCOL_ID = 0x15
    const val ERR_INVALID_FILTER_ID = 0x16
    const val ERR_NO_FLOW_CONTROL = 0x17
    const val ERR_NOT_UNIQUE = 0x18
    const val ERR_INVALID_BAUDRATE = 0x19
    const val ERR_INVALID_DEVICE_ID = 0x1A

    private val names = mapOf(
        STATUS_NOERROR to "STATUS_NOERROR", ERR_NOT_SUPPORTED to "ERR_NOT_SUPPORTED",
        ERR_INVALID_CHANNEL_ID to "ERR_INVALID_CHANNEL_ID", ERR_INVALID_PROTOCOL_ID to "ERR_INVALID_PROTOCOL_ID",
        ERR_NULL_PARAMETER to "ERR_NULL_PARAMETER", ERR_INVALID_IOCTL_VALUE to "ERR_INVALID_IOCTL_VALUE",
        ERR_INVALID_FLAGS to "ERR_INVALID_FLAGS", ERR_FAILED to "ERR_FAILED",
        ERR_DEVICE_NOT_CONNECTED to "ERR_DEVICE_NOT_CONNECTED", ERR_TIMEOUT to "ERR_TIMEOUT",
        ERR_INVALID_MSG to "ERR_INVALID_MSG", ERR_INVALID_TIME_INTERVAL to "ERR_INVALID_TIME_INTERVAL",
        ERR_EXCEEDED_LIMIT to "ERR_EXCEEDED_LIMIT", ERR_INVALID_MSG_ID to "ERR_INVALID_MSG_ID",
        ERR_DEVICE_IN_USE to "ERR_DEVICE_IN_USE", ERR_INVALID_IOCTL_ID to "ERR_INVALID_IOCTL_ID",
        ERR_BUFFER_EMPTY to "ERR_BUFFER_EMPTY", ERR_BUFFER_FULL to "ERR_BUFFER_FULL",
        ERR_BUFFER_OVERFLOW to "ERR_BUFFER_OVERFLOW", ERR_PIN_INVALID to "ERR_PIN_INVALID",
        ERR_CHANNEL_IN_USE to "ERR_CHANNEL_IN_USE", ERR_MSG_PROTOCOL_ID to "ERR_MSG_PROTOCOL_ID",
        ERR_INVALID_FILTER_ID to "ERR_INVALID_FILTER_ID", ERR_NO_FLOW_CONTROL to "ERR_NO_FLOW_CONTROL",
        ERR_NOT_UNIQUE to "ERR_NOT_UNIQUE", ERR_INVALID_BAUDRATE to "ERR_INVALID_BAUDRATE",
        ERR_INVALID_DEVICE_ID to "ERR_INVALID_DEVICE_ID",
    )

    fun name(code: Int): String = names[code] ?: "0x%02X".format(code)
}

/** PassThruIoctl IDs. */
object J2534Ioctl {
    const val GET_CONFIG = 0x01
    const val SET_CONFIG = 0x02
    const val READ_VBATT = 0x03
    const val FIVE_BAUD_INIT = 0x04
    const val FAST_INIT = 0x05
    const val CLEAR_TX_BUFFER = 0x07
    const val CLEAR_RX_BUFFER = 0x08
    const val CLEAR_PERIODIC_MSGS = 0x09
    const val CLEAR_MSG_FILTERS = 0x0A
    const val CLEAR_FUNCT_MSG_LOOKUP_TABLE = 0x0B
    const val ADD_TO_FUNCT_MSG_LOOKUP_TABLE = 0x0C
    const val DELETE_FROM_FUNCT_MSG_LOOKUP_TABLE = 0x0D
    const val READ_PROG_VOLTAGE = 0x0E
}

/** GET_CONFIG / SET_CONFIG parameter IDs. */
object J2534Config {
    const val DATA_RATE = 0x01
    const val LOOPBACK = 0x03
    const val NODE_ADDRESS = 0x04
    const val NETWORK_LINE = 0x05
    const val P1_MIN = 0x06
    const val P1_MAX = 0x07
    const val P2_MIN = 0x08
    const val P2_MAX = 0x09
    const val P3_MIN = 0x0A
    const val P3_MAX = 0x0B
    const val P4_MIN = 0x0C
    const val P4_MAX = 0x0D
    const val W1 = 0x0E
    const val W2 = 0x0F
    const val W3 = 0x10
    const val W4 = 0x11
    const val W5 = 0x12
    const val TIDLE = 0x13
    const val TINIL = 0x14
    const val TWUP = 0x15
    const val PARITY = 0x16
    const val BIT_SAMPLE_POINT = 0x17
    const val SYNC_JUMP_WIDTH = 0x18
    const val W0 = 0x19
    const val T1_MAX = 0x1A
    const val T2_MAX = 0x1B
    const val T4_MAX = 0x1C
    const val T5_MAX = 0x1D
    const val ISO15765_BS = 0x1E
    const val ISO15765_STMIN = 0x1F
    const val DATA_BITS = 0x20
    const val FIVE_BAUD_MOD = 0x21
    const val BS_TX = 0x22
    const val STMIN_TX = 0x23
    const val T3_MAX = 0x24
    const val ISO15765_WFT_MAX = 0x25

    const val NO_PARITY = 0
    const val ODD_PARITY = 1
    const val EVEN_PARITY = 2

    const val DATA_BITS_8 = 0
    const val DATA_BITS_7 = 1
}

/** PassThruStartMsgFilter types. */
object J2534Filter {
    const val PASS_FILTER = 0x01
    const val BLOCK_FILTER = 0x02
    const val FLOW_CONTROL_FILTER = 0x03
}

/** PassThruConnect flags. */
object J2534ConnectFlags {
    const val CAN_29BIT_ID = 0x0100
    const val ISO9141_NO_CHECKSUM = 0x0200
    const val CAN_ID_BOTH = 0x0800
    const val ISO9141_K_LINE_ONLY = 0x1000
}

/** PASSTHRU_MSG.TxFlags bits. */
object J2534TxFlags {
    const val ISO15765_FRAME_PAD = 0x0040
    const val ISO15765_ADDR_TYPE = 0x0080
    const val CAN_29BIT_ID = 0x0100
    const val WAIT_P3_MIN_ONLY = 0x0200
    const val SW_CAN_HV_TX = 0x0400
    const val SCI_MODE = 0x400000
    const val SCI_TX_VOLTAGE = 0x800000
}

/** PASSTHRU_MSG.RxStatus bits. */
object J2534RxStatus {
    const val TX_MSG_TYPE = 0x0001
    const val START_OF_MESSAGE = 0x0002
    const val RX_BREAK = 0x0004
    const val TX_INDICATION = 0x0008
    const val ISO15765_PADDING_ERROR = 0x0010
    const val ISO15765_ADDR_TYPE = 0x0080
    const val CAN_29BIT_ID = 0x0100
}

/** Fixed sizes of the 04.04 API. */
object J2534Limits {
    /** PASSTHRU_MSG.Data capacity. */
    const val MAX_MSG_DATA = 4128
    /** Pass + block filters per channel (flow-control filters counted separately by ISO15765 drivers). */
    const val MAX_FILTERS = 10
    const val MAX_PERIODIC_MSGS = 10
    /** Mask/pattern bytes compared by a filter. */
    const val MAX_FILTER_BYTES = 12
}
