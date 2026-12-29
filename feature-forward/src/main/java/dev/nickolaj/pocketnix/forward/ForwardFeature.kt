package dev.nickolaj.pocketnix.forward

import android.os.SystemClock
import android.util.Log
import dev.nickolaj.pocketnix.agent.ControlChannel
import dev.nickolaj.pocketnix.agent.Forward
import dev.nickolaj.pocketnix.agent.PortListeners
import dev.nickolaj.pocketnix.agent.Wire
import dev.nickolaj.pocketnix.core.Banner
import dev.nickolaj.pocketnix.core.BannerTone
import dev.nickolaj.pocketnix.core.Feature
import dev.nickolaj.pocketnix.core.FeatureHost
import dev.nickolaj.pocketnix.core.FeatureUi
import dev.nickolaj.pocketnix.core.GuestRecord
import dev.nickolaj.pocketnix.core.NoFeatureUi
import dev.nickolaj.pocketnix.core.guard
import dev.nickolaj.pocketnix.core.runSuspendCatching
import java.io.Closeable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Where every guest's offers are shown: [OfferNotifications] on the phone. */
interface OfferNotices {
    /** The offers shown, the newest last. */
    val shown: StateFlow<List<PortOffer>>

    /** Shows [offers], each in place of the last of its port. */
    fun post(offers: List<PortOffer>)

    /** Withdraws [guest]'s offers of [ports]. */
    fun cancel(guest: String, ports: Collection<Int>)
}

/**
 * Port forwards to the guest ([forwards]): the module's, and those the user
 * allows from offers of the guest's listeners ([ForwardOffers], shown by
 * [notices]). They listen through an agent restart and end with the guest,
 * as the offers do. An agent without the forward feature gets neither.
 *
 * A guest not on this phone doesn't get to open the phone's ports: its module
 * forwards are offers too, TCP ones only as an offer can't say UDP, and none of
 * its forwards leaves the loopback, whatever it asks.
 */
class ForwardFeature(
    private val forwards: PortForwards,
    internal val notices: OfferNotices,
    /** Outlives the attaches: an answer from a notification runs here. */
    private val scope: CoroutineScope,
    /** A monotonic clock in milliseconds. */
    private val now: () -> Long = SystemClock::elapsedRealtime,
    /** Shared across simultaneously connected guests to skip taken ports and name bind conflicts. */
    private val registry: PortRegistry = PortRegistry()
) : Feature,
    Closeable {
    override val id = Wire.FEATURE_FORWARD

    private val _errors = MutableStateFlow<List<String>>(emptyList())

    /** Why forwards couldn't listen, for the UI. */
    val errors: StateFlow<List<String>> = _errors.asStateFlow()

    // What forwards.listening() said after the last apply, to wait on.
    private val listening = MutableStateFlow<List<Forward>>(emptyList())

    /** The TCP forwards listening on their phone port now, which a localhost link may be pointed at. */
    fun listeningForwards(): List<Forward> = listening.value

    private val _offers = MutableStateFlow(ForwardOffers())

    /** The guest listeners offered as forwards this boot, and the user's answers. */
    val offers: StateFlow<ForwardOffers> = _offers.asStateFlow()

    // This guest's offers as last posted; touched only on the host's thread.
    private var posted = emptyList<PortOffer>()

    // The last attach's host, for answers while the agent restarts.
    @Volatile private var host: FeatureHost? = null

    // The last attach's job and the last stop's closing of its forwards; touched only on the host's thread.
    private var attachJob: Job? = null
    private var closing: Job? = null

    private val module: List<Forward> get() = host?.let { h -> h.control.config.value?.forwards.orEmpty().takeIf { h.engine.value.localDisk } }.orEmpty()

    override val ui: FeatureUi = Contributions(
        _errors.map { errs -> errs.map { Banner("forward-error:$it", it, tone = BannerTone.ERROR) } }.stateIn(scope, SharingStarted.Eagerly, emptyList())
    )

    override fun attach(host: FeatureHost, scope: CoroutineScope) {
        this.host = host
        attachJob = scope.coroutineContext[Job]
        val control = host.control
        val closed = closing
        val onPhone = host.engine.value.localDisk
        if ((host.link.value as? ControlChannel.Link.Up)?.serves(Wire.FEATURE_FORWARD) == true) {
            scope.launch {
                // A dropped stream keeps the last snapshot; the next one replaces it.
                combine(control.portListeners, control.config) { l, cfg -> l to cfg?.forwards.orEmpty() }.collect { (l, module) ->
                    if (onPhone) {
                        if (l != null) _offers.update { it.observe(l.ports, l.lan, module, now()) }
                    } else {
                        val asked = askedOf(module)
                        val ports = (asked.keys + l?.ports.orEmpty()).take(PortListeners.MAX_PORTS)
                        _offers.update { it.observe(ports, lan = false, emptyList(), now(), asked) }
                    }
                }
            }
        }
        scope.launch {
            _offers.collectLatest { o ->
                val at = o.nextExpiry() ?: return@collectLatest
                delay(at - now())
                _offers.update { it.expire(now()) }
            }
        }
        scope.launch {
            // It takes back the phone ports that the last guest's offers named.
            closed?.join()
            // Another guest's forward may have taken a port that an offer names.
            combine(_offers, host.guest, registry.owners) { o, guest, _ -> o to guest }.collect { (o, guest) ->
                val open = o.offers.values.filter { it.state == ForwardOffers.State.OFFERED }
                guard("withdrawing port offers") { notices.cancel(guest.id, posted.map { it.port } - open.map { it.port }.toSet()) }
                val phone = promise(guest.id, open)
                val offers = open.map { PortOffer(guest, it.port, phone[it.port], it.lan, it.failure, asked = it.wanted != null) }
                val new = offers - posted.toSet()
                if (new.isNotEmpty()) guard("offering ports") { notices.post(new) }
                // Last: what an agent restart cuts off is still to be offered.
                posted = offers
            }
        }
        scope.launch {
            // Closing the last guest's forwards later would close this guest's too.
            closed?.join()
            combine(control.config, _offers) { cfg, o ->
                val module = cfg?.forwards.orEmpty().takeIf { onPhone }.orEmpty()
                module to o.forwards(module)
            }
                .distinctUntilChanged()
                .collectLatest { (module, session) -> keep(module + session, session, host) }
        }
    }

    /** [PortRegistry.promise] for [guest], whose own forwards' ports none gets. */
    private suspend fun promise(guest: String, open: Collection<ForwardOffers.Offer>): Map<Int, Int> {
        val taken = _offers.value.takenPhonePorts(module)
        return withContext(Dispatchers.IO) { registry.promise(guest, open, taken) }
    }

    /** Applies [fw], of which [session] are allowed offers, retrying while some can't listen. */
    private suspend fun keep(fw: List<Forward>, session: List<Forward>, host: FeatureHost) {
        val dialer = host.dialer
        val guest = host.guest.value
        _errors.value = applyForwards(fw, dialer, guest)
        listening.value = forwards.listening()
        if (dialer == null) return
        // A session forward that can't listen goes back to an offer rather than into the retries.
        for (f in session.filter { forwards.failure(it) != null }) {
            val holder = registry.ownerOf(f.hostPort, f.udp, guest.id)
            val reason = if (holder != null) "Phone port ${f.hostPort} is in use by ${holder.name}." else "Phone port ${f.hostPort} couldn't listen."
            _offers.update { it.bindFailed(f.guestPort, f.hostPort, reason) }
        }
        // A port another app or host holds may come free: keep trying, less and less often.
        var wait = RETRY_MS
        while (_errors.value.isNotEmpty()) {
            delay(wait)
            wait = (wait * 2).coerceAtMost(RETRY_MAX_MS)
            _errors.value = applyForwards(fw, dialer, guest)
            listening.value = forwards.listening()
        }
    }

    private suspend fun applyForwards(fw: List<Forward>, dialer: dev.nickolaj.pocketnix.agent.AgentDialer?, guest: GuestRecord): List<String> = withContext(Dispatchers.IO) {
        val raw = forwards.apply(fw, dialer)
        registry.update(guest, forwards.allListening())
        val failures = forwards.failures()
        if (failures.isEmpty()) return@withContext raw
        failures.map { (f, msg) ->
            val holder = registry.ownerOf(f.hostPort, f.udp, guest.id)
            if (holder != null) {
                val port = if (f.udp) "udp port ${f.hostPort}" else "port ${f.hostPort}"
                "forward ${f.name}: $port is in use by ${holder.name}"
            } else {
                msg
            }
        }
    }

    override fun detach(closeWindows: Boolean) {
        // An agent restart keeps the forwards listening and the offers as they are.
        if (!closeWindows) return
        val attach = attachJob
        val before = closing
        val guestId = host?.guest?.value?.id
        // Off the host's thread, as closing a stream may do I/O and apply may wait on another apply's binds. And not in
        // [scope], which a guest that's removed takes along at once: its phone ports would stay taken.
        closing = CoroutineScope(Dispatchers.IO).launch {
            // A cancelled apply may be past its check and still to run: after this one, it would listen for a stopped guest.
            attach?.join()
            before?.join()
            guard("closing the forwards") {
                _errors.value = forwards.apply(emptyList(), null)
                if (guestId != null) registry.clear(guestId)
                listening.value = forwards.listening()
            }
        }
        _offers.value = ForwardOffers()
        if (guestId != null) guard("withdrawing port offers") { notices.cancel(guestId, posted.map { it.port }) }
        posted = emptyList()
    }

    /** The guest is removed, whose stop [detach] may not have heard of. */
    override fun close() = detach(closeWindows = true)

    override fun dump(): List<String> = listOf(
        "forwards listening=${listening.value.joinToString(",") { "${it.hostPort}:${it.guestPort}" }} failing=${_errors.value.size}"
    ) + forwards.problems()

    /**
     * Answers guest [port]'s offer: allowing makes it a session forward on the
     * phone port its notice names ([PortRegistry.promise]), which listens once
     * the forwards are applied; dismissing hides it for the rest of the boot.
     * Throws when the port isn't offered, no phone port is free (which the
     * offer then says), or an Allow was for [shownLan] and the offer now says
     * otherwise, or its phone port is another's by now: its notification has been
     * replaced, to be answered anew. So it does for an answer meant for [guest],
     * when that isn't the active one.
     */
    suspend fun answerOffer(port: Int, allow: Boolean, shownLan: Boolean? = null, guest: String? = null) {
        if (guest != null && guest != host?.guest?.value?.id) error("that offer of port $port was another guest's")
        val o = _offers.value
        val offer = o.offers[port] ?: error("guest port $port isn't offered")
        if (!allow) {
            _offers.update { it.dismiss(port) }
            return
        }
        if (offer.state == ForwardOffers.State.ALLOWED) return
        if (shownLan != null && shownLan != offer.lan) error("guest port $port's offer changed")
        if (port !in o.listening) error("nothing listens on guest port $port")
        val module = module
        val id = host?.guest?.value?.id ?: error("no guest offers port $port")
        val told = shownLan?.let { posted.find { it.port == port }?.phonePort }
        // Another Allow may take the picked port while this one probes: pick again then.
        repeat(ALLOW_ATTEMPTS) {
            val phone = promise(id, _offers.value.offers.values.filter { it.state == ForwardOffers.State.OFFERED || it.port == port })[port]
            if (phone == null) {
                _offers.update { it.allowFailed(port, "No phone port from ${offer.phoneFrom} up is free.") }
                error("no phone port from ${offer.phoneFrom} up is free")
            }
            if (told != null && phone != told) {
                _offers.update { it.allowFailed(port, "Phone port $told is in use by now.") }
                error("phone port $told is in use by now")
            }
            var allowed = false
            _offers.update { s -> s.allowUnlessTaken(port, phone, module, offer.lan)?.also { allowed = true } ?: s.also { allowed = false } }
            if (allowed) return
        }
        error("guest port $port's phone port kept being taken")
    }

    /**
     * Guest [port]'s forward once it listens, allowing its offer first as a
     * tap on a localhost link does. Throws as [answerOffer] does, when
     * the forward's phone port couldn't listen, or after [LINK_WAIT_MS].
     */
    suspend fun forwardForLink(port: Int): Forward {
        answerOffer(port, allow = true)
        return withTimeoutOrNull(LINK_WAIT_MS) {
            combine(listening, _offers) { l, o -> l.firstOrNull { !it.udp && it.guestPort == port } to o.offers[port] }
                .map { (f, o) ->
                    if (f == null && o?.state != ForwardOffers.State.ALLOWED) error(o?.failure ?: "guest port $port is no longer allowed")
                    f
                }
                .first { it != null }
        } ?: error("guest port $port's forward isn't listening")
    }

    /** [answerOffer] from a notification: a failure is logged. */
    fun answerOfferLater(port: Int, allow: Boolean, shownLan: Boolean? = null, guest: String? = null) {
        scope.launch { runSuspendCatching { answerOffer(port, allow, shownLan, guest) }.onFailure { Log.w(TAG, "offer $port: ${it.message}") } }
    }

    /** Only banners: the forwards' failures. */
    private class Contributions(override val banners: StateFlow<List<Banner>>) : NoFeatureUi()

    private companion object {
        const val TAG = "ForwardFeature"
        const val MAX_PORT = 65535

        /** The ports [module] asks for, as offers take them: only TCP, and in range. */
        fun askedOf(module: List<Forward>): Map<Int, Int> = module.filter { !it.udp && it.guestPort in 1..MAX_PORT && it.hostPort in 1..MAX_PORT }
            .associate { it.guestPort to it.hostPort }

        const val RETRY_MS = 30_000L
        const val RETRY_MAX_MS = 600_000L

        // How long a link tap waits for its new session forward to listen.
        const val LINK_WAIT_MS = 10_000L

        /** How often an Allow picks a phone port again when another Allow took it meanwhile. */
        const val ALLOW_ATTEMPTS = 3
    }
}
