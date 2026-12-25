package io.github.zawa356.romlogger.j2534.elm327

import io.github.zawa356.romlogger.j2534.obd.Obd2Transport
import io.github.zawa356.romlogger.j2534.obd.Obd2TransportException
import io.github.zawa356.romlogger.j2534.obd.ObdOnUds

/**
 * [Obd2Transport] over a started [Elm327Session], for one ECU.
 *
 * The adapter answers a request as a whole, ending with its own timer, so the exchange happens
 * inside [send] and [receive] only hands out what was collected: the timeout of `Obd2Client`
 * does not have to cover Bluetooth latency. Silence (`NO DATA`, no prompt) is "nothing
 * received"; every other failure is an [Obd2TransportException] whose [lastFailure] keeps the
 * exact kind (used by [Elm327MeasurementSource]).
 *
 * Late ECU answers: after an unanswered request, the same request is repeated only once
 * [lateAnswerWindowMs] (after a response-pending: [pendingWindowMs]) have passed, because an
 * answer to the first one could not be told from an answer to the second. Two answers of one
 * ECU to one request are ambiguous and both are dropped.
 *
 * Several transports (one per ECU) can share a session; each selects its pair before sending.
 *
 * On K-Line the adapter's default (functional) header is always used, on CAN also when the
 * adapter refuses `AT SH`. A request meant for one ECU then goes out only if it is a service of
 * [FUNCTIONAL_SERVICES], which every ECU may be asked; anything else is refused. Other ECUs'
 * answers are filtered here; where the adapter shows no sender, an answer to a functional
 * request counts only if exactly one ECU had answered the opening request.
 */
class Elm327Obd2Transport @JvmOverloads constructor(
    private val session: Elm327Session,
    /** CAN response id or K-Line address; default: the engine ECU if it answered, else the first one. */
    ecu: Int? = null,
    private val lateAnswerWindowMs: Int = 300,
    private val pendingWindowMs: Int = 2_000,
    /**
     * Fixed pair instead of an ECU found by the opening request, e.g. a manufacturer control
     * unit that does not take part in OBD-II. Requests go there physically or not at all.
     */
    private val target: Elm327Address? = null,
) : Obd2Transport {
    private val info = checkNotNull(session.info) { "session is not started" }

    /** The ECU whose answers are delivered; null when the adapter shows no headers. */
    val ecu: Int? = when {
        !info.headersShown -> null
        target != null -> target.responseId
        ecu != null -> ecu.also { require(it in info.ecus) { "this ECU did not answer the opening request" } }
        else -> info.ecus.firstOrNull { it in PREFERRED } ?: info.ecus.first()
    }

    /** The last request's failure, or null when an answer of [ecu] was received. */
    var lastFailure: Elm327Reply.Failed? = null
        private set

    /** Kinds of all failures thrown since the caller last cleared it. */
    internal val raised = LinkedHashSet<Elm327Error>()

    /** Complete answers of other ECUs seen and dropped. */
    var foreignAnswers = 0
        private set

    private val obdOnUds = info.obdOnUds && target == null

    private val queue = ArrayDeque<ByteArray>()
    private val unanswered = HashMap<List<Byte>, Long>()

    override fun send(request: ByteArray, functional: Boolean) {
        queue.clear()
        lastFailure = null
        val uds = if (obdOnUds) ObdOnUds.request(request) else null
        if (uds == null) return exchange(request, functional)
        exchange(uds, functional)
        for (i in queue.indices) queue[i] = ObdOnUds.answer(queue[i])
    }

    private fun exchange(request: ByteArray, functional: Boolean) {
        val to = destination(functional)
        // Before anything is written, addressing included.
        if (session.ready) session.refusal(request, to)?.let { raise(Elm327Reply.Failed(Elm327Error.REFUSED, it)) }
        if (!functional && to == null) mayBroadcast(request)
        waitForLateAnswers(request)
        if (to != null) address(to, request, functional)
        when (val reply = session.request(request)) {
            is Elm327Reply.Messages -> accept(request, reply.messages)
            is Elm327Reply.Failed -> {
                if (reply.error == Elm327Error.NO_DATA || reply.error == Elm327Error.NO_PROMPT) {
                    note(request, lateAnswerWindowMs)
                    lastFailure = reply
                } else {
                    raise(reply)
                }
            }
        }
    }

    override fun receive(timeoutMs: Int): ByteArray? = queue.removeFirstOrNull()

    private fun accept(request: ByteArray, all: List<Elm327Message>) {
        if (ecu == null && info.responders != 1 && session.address?.functional != false) {
            ambiguous(request, "answer of an unknown ECU: ${info.responders} answered the opening request")
        }
        val mine = all.filter { it.ecu == ecu }.map { it.payload }
        foreignAnswers += all.size - mine.size
        if (mine.isEmpty()) {
            note(request, lateAnswerWindowMs)
            lastFailure = Elm327Reply.Failed(Elm327Error.NO_DATA, "only other ECUs answered")
            return
        }
        val sid = request[0]
        val (pending, final) = mine.partition { it.size >= 3 && it[0] == 0x7F.toByte() && it[1] == sid && it[2] == 0x78.toByte() }
        val relevant = final.filter { answers(it, request) }
        if (relevant.size > 1) ambiguous(request, "several answers of one ECU to one request")
        // A negative response names the service only: it may belong to the earlier request.
        val negative = relevant.singleOrNull()?.get(0) == 0x7F.toByte()
        val now = System.nanoTime()
        if (negative && unanswered.any { (k, until) -> k.first() == sid && until - now > 0 }) ambiguous(request, "negative response after an unanswered request")
        if (relevant.isEmpty()) note(request, if (pending.isNotEmpty()) pendingWindowMs else lateAnswerWindowMs)
        queue += pending
        queue += final
    }

    /** Positive answer with the same service and identifier, or a negative one to the service. */
    private fun answers(p: ByteArray, request: ByteArray): Boolean {
        if (p[0] == 0x7F.toByte()) return p.size >= 2 && p[1] == request[0]
        if (p[0].toInt() and 0xFF != (request[0].toInt() and 0xFF) + 0x40) return false
        // An SSM answer does not repeat the address, only the length can be compared (SsmCanClient).
        if (request[0].toInt() and 0xFF >= 0xA0) return true
        val idBytes = if (request[0].toInt() == 0x22) 2 else 1
        // A batch may be answered from any of its members on; others name one identifier.
        if (request[0].toInt() == 0x01 && request.size > 2) return p.size > 1 && request.drop(1).contains(p[1])
        return (1..minOf(idBytes, request.size - 1)).all { it < p.size && p[it] == request[it] }
    }

    private fun ambiguous(request: ByteArray, why: String): Nothing {
        note(request, lateAnswerWindowMs)
        raise(Elm327Reply.Failed(Elm327Error.AMBIGUOUS, why))
    }

    private fun raise(f: Elm327Reply.Failed): Nothing {
        lastFailure = f
        raised += f.error
        throw Obd2TransportException(f.error.status, "ELM327 ${f.error.name}: ${f.detail}")
    }

    private fun note(request: ByteArray, windowMs: Int) {
        unanswered[request.toList()] = System.nanoTime() + windowMs * 1_000_000L
    }

    private fun waitForLateAnswers(request: ByteArray) {
        val until = unanswered.remove(request.toList()) ?: return
        val leftMs = (until - System.nanoTime()) / 1_000_000L
        if (leftMs > 0 && session.ready) Thread.sleep(leftMs)
        unanswered.values.removeAll { it - System.nanoTime() <= 0 }
    }

    /** Null = the adapter's default header (K-Line, or nobody to address). */
    private fun destination(functional: Boolean): Elm327Address? {
        if (target != null || !info.protocol.isCan) return target
        val e = ecu
        // Only while the header is untouched: another transport may have selected its own ECU since.
        if (e == null && functional && session.address == null) return null
        val ext = info.protocol.framing == Elm327Framing.CAN_29BIT
        // Without headers the sender is unknown; the engine ECU's id is the only defensible target.
        return Elm327Address.obd(e ?: if (ext) 0x18DAF110 else 0x7E8, functional, ext)
    }

    private fun mayBroadcast(request: ByteArray) {
        if (request.isEmpty() || request[0].toInt() !in FUNCTIONAL_SERVICES && !(obdOnUds && ObdOnUds.refusal(request) == null)) {
            raise(Elm327Reply.Failed(Elm327Error.REFUSED, "this request is meant for one ECU, but the adapter cannot address it"))
        }
    }

    private fun address(to: Elm327Address, request: ByteArray, functional: Boolean) {
        val r = session.select(to)
        if (r == Elm327SettingResult.OK) return
        // Only a generic OBD request may go out on the untouched default header instead.
        if (r == Elm327SettingResult.NOT_SUPPORTED && target == null && session.address == null) {
            if (!functional) mayBroadcast(request)
            return
        }
        raise(
            when {
                !session.ready -> Elm327Reply.Failed(session.endError ?: Elm327Error.SESSION_DOWN, "session ended while addressing")
                r == Elm327SettingResult.REFUSED -> Elm327Reply.Failed(Elm327Error.REFUSED, "this address does not fit the bus")
                else -> Elm327Reply.Failed(Elm327Error.NOT_UNDERSTOOD, "addressing could not be set; request not sent")
            },
        )
    }

    private companion object {
        /** Services of SAE J1979 every ECU may be asked at once. */
        val FUNCTIONAL_SERVICES = setOf(0x01, 0x09)

        /** Engine ECU: 11-bit, 29-bit, K-Line address. */
        val PREFERRED = setOf(0x7E8, 0x18DAF110, 0x10)
    }
}
