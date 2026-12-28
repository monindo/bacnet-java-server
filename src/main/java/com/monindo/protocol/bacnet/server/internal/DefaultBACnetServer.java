package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.apdu.DeviceManagementCodec;
import com.monindo.protocol.bacnet.apdu.DiscoveryCodec;
import com.monindo.protocol.bacnet.AbortReason;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetClosedException;
import com.monindo.protocol.bacnet.server.BACnetServer;
import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.tsm.TsmLimits;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.server.LocalObject;
import com.monindo.protocol.bacnet.server.ScheduledWrite;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.RejectReason;
import com.monindo.protocol.bacnet.server.ServerLimits;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.ApduCodec;
import com.monindo.protocol.bacnet.apdu.Password;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.support.Diagnostics;
import com.monindo.protocol.bacnet.support.FrameRedaction;
import com.monindo.protocol.bacnet.support.RateLimiter;
import com.monindo.protocol.bacnet.support.SerialLane;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.codec.EncodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.server.ServerStatistics;
import com.monindo.protocol.bacnet.transport.BvlcCodec;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.DeviceIdentity;
import com.monindo.protocol.bacnet.node.internal.LinkOpener;
import com.monindo.protocol.bacnet.node.internal.NodeSettings;
import com.monindo.protocol.bacnet.node.internal.Reach;
import com.monindo.protocol.bacnet.node.internal.ServerRole;
import com.monindo.protocol.bacnet.transport.Link;
import com.monindo.protocol.bacnet.tsm.Frames;
import com.monindo.protocol.bacnet.tsm.TransactionManager;
import com.monindo.protocol.bacnet.tsm.TsmEvents;
import com.monindo.protocol.bacnet.type.ExtendedNotificationParameter;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The {@link BACnetServer} implementation. Not part of the exported API: build it with {@link BACnetServer#builder()}.
 *
 * <p>The server is one role of a node ({@link DefaultBACnetNode}), its own or one shared with a client. The node owns
 * the link, decodes what arrives and calls the {@link Role}.
 *
 * <p>Receive path (receive thread, never blocks, never runs application code): confirmed requests pass the duplicate check and the request rate limit, then wait in a bounded
 * queue for the request workers ({@link RequestScheduler}), which decode, execute and answer them. Who-Is and Who-Has are answered on the
 * receive thread under the I-Am rate limit. Segment-ACKs and Aborts from requesters go to the {@link SegmentSender};
 * answers to the server's confirmed COV notifications go to its {@link TransactionManager}.
 *
 * <p>Device management: DeviceCommunicationControl and ReinitializeDevice run on a request worker as policy →
 * password → action. While communication is {@code DISABLED}, the receive path drops every datagram except those two
 * confirmed requests; while it is {@code INITIATION_DISABLED}, requests are answered but no COV notification or
 * I-Have is sent, and pending confirmed notifications are failed so that they are not retried.
 */
public final class DefaultBACnetServer implements BACnetServer {

    private enum State { NEW, RUNNING, CLOSED }

    private final ServerConfig config;
    private final ServerLimits limits;
    private final DecodeLimits decodeLimits;
    private final DefaultBACnetNode node;
    /** Whether the node is the server's own: it is then started and closed with the server. */
    private final boolean ownsNode;
    private final ThreadFactory threadFactory;
    private final ScheduledExecutorService scheduler;
    private final Executor callbackExecutor;
    /** Application listeners run one at a time, in the order of the requests that caused them. */
    private final SerialLane listeners;
    private final Role role = new Role();
    private final NotificationEvents tsmEvents = new NotificationEvents();
    private final Counters stats = new Counters();
    /** The time zone of the local times the server keeps (file modification, log records, event time stamps). */
    private final ZoneId zone;
    private final Diagnostics diagnostics;
    private final ObjectDatabase database;
    private final Outbox outbox;
    private final CovHandler cov;
    private final DiscoveryHandler discovery;
    private final RecipientBindings bindings;
    private final EventDistributor notifications;
    private final ScheduledWriter schedules;
    private final LogReader logs;
    private final TimeSynchronizer times;
    private final DeviceManagementHandler devices;
    /** The service that executes each confirmed request, by service choice. */
    private final Map<Integer, ConfirmedHandler> handlers;
    /** What the server adds to a BACnet/SC link, or {@code null} on BACnet/IP. */
    private final ScServerLink sc;
    private final SegmentSender segments;
    private final SegmentReceiver requestSegments;
    private final MessageHandler messages;
    private final AlarmEventHandler alarms;
    private final ResponseCache responses;
    /** {@code null} without a state store. */
    private final StatePersistence persistence;
    /** How long a request's late answer is still sent: the duplicate window. */
    private final long answerWindowNanos;
    private final RateLimiter requestLimiter;
    private final RequestScheduler requests;
    private final Object lifecycle = new Object();
    private volatile State state = State.NEW;
    /** Opens the node's BACnet/SC link, or {@code null} on BACnet/IP. */
    private final LinkOpener secureOpener;
    private ScheduledFuture<?> sweeper;

    /**
     * @param config                the validated configuration
     * @param deviceControlPassword the password DeviceCommunicationControl and ReinitializeDevice must carry, or
     *                              {@code null}; the server keeps a copy, the caller keeps (and clears) its own
     */
    public DefaultBACnetServer(ServerConfig config, Password deviceControlPassword) {
        this.config = Objects.requireNonNull(config, "config");
        this.limits = config.limits();
        this.zone = config.clock().getZone();
        this.decodeLimits = new DecodeLimits(limits.maxNestingDepth(), limits.maxDecodedValues());
        this.ownsNode = config.node() == null;
        this.node = ownsNode ? privateNode(config) : (DefaultBACnetNode) config.node();
        this.threadFactory = node.threadFactory();
        this.scheduler = node.scheduler();
        this.callbackExecutor = node.callbackExecutor();
        this.listeners = new SerialLane(callbackExecutor);
        this.diagnostics = new Diagnostics(config.execution().diagnosticListener(), callbackExecutor, stats.eventsSuppressed::increment,
                stats.listenerFailures::increment, limits.maxDiagnosticEventsPerSecond());
        diagnostics.reporter(node::reported);
        if (node.anomalyReports() != null) {
            node.anomalyReports().library("bacnet-server", DefaultBACnetServer.class);
        }
        this.database = new ObjectDatabase(config);
        database.addPorts(routingPorts(node, config));
        this.outbox = new Outbox(this::link, stats, diagnostics, new RateLimiter(limits.maxErrorRepliesPerSecond()));
        this.segments = new SegmentSender(limits.maxSegmentedResponses(), limits.maxSegmentedResponsesPerPeer(),
                limits.proposedWindowSize(), config.timers().retries(), config.timers().segmentTimeout(), scheduler, outbox::send,
                () -> diagnostics.emit(Kind.SEGMENTATION_FAILURE, null, "segmented response aborted: no Segment-ACK"));
        this.requestSegments = new SegmentReceiver(limits.maxSegmentedRequests(), limits.maxSegmentedRequestsPerPeer(),
                limits.maxSegmentsPerRequest(), limits.proposedWindowSize(),
                config.timers().segmentTimeout(), scheduler, new SegmentReceiverOutput());
        this.requestLimiter = new RateLimiter(limits.maxRequestsPerSecond());
        this.requests = new RequestScheduler(limits.maxQueuedRequests(), limits.maxConcurrentRequests(),
                e -> failed("request", e));
        long window = config.timers().apduTimeout().toNanos() * (config.timers().retries() + 1L);
        this.responses = new ResponseCache(limits.duplicateCacheSize(), window);
        this.answerWindowNanos = window;
        var store = config.stateStore().orElse(null);
        if (store != null && node.isVirtual()) {
            throw new IllegalStateException("stateStore(..) is not available on a virtual device: its thread would "
                    + "break the thread budget of the virtual network");
        }
        this.persistence = store == null ? null : new StatePersistence(store, database,
                stats, diagnostics, limits.stateCommitTimeout().toNanos(), this::sendLate);
        ServerContext context = new ServerContext(config, decodeLimits, database, stats, diagnostics,
                listeners, persistence, node);
        this.devices = new DeviceManagementHandler(context, node, () -> state != State.CLOSED, deviceControlPassword);
        this.cov = new CovHandler(context, node, this::link, outbox, devices::communication, tsmEvents);
        this.discovery = new DiscoveryHandler(context, outbox, devices::communication,
                new RateLimiter(limits.maxIAmPerSecond()));
        RecipientAddresses recipients = new RecipientAddresses(config, node);
        try {
            this.database.setRecipientRules(recipients, node.isRouter() ? List.of(1, 2) : List.of(0));
        } catch (IllegalArgumentException e) { // a recipient of the time master is refused: nothing stays open
            if (ownsNode) {
                node.close();
            }
            throw e;
        }
        this.bindings = new RecipientBindings(recipients, outbox, diagnostics, node.isVirtual());
        this.notifications = new EventDistributor(context, outbox, devices::communication, tsmEvents, recipients,
                bindings);
        this.schedules = new ScheduledWriter(context, devices::communication, tsmEvents, bindings);
        this.database.schedules().setReporter(this::scheduledWrite);
        this.logs = new LogReader(context, devices::communication, tsmEvents, bindings);
        this.times = new TimeSynchronizer(context, outbox, devices::communication, recipients, bindings);
        this.database.setListener(new ObjectDatabase.ChangeListener() {
            @Override
            public void changed(ObjectIdentifier object) {
                notifications.objectChanged(object);
                cov.engine().objectChanged(object);
                schedules.objectChanged(object);
                logs.objectChanged(object);
            }

            @Override
            public void removed(ObjectIdentifier object) {
                cov.engine().objectRemoved(object);
                schedules.objectChanged(object);
                logs.objectChanged(object);
            }
        });
        this.messages = new MessageHandler(context);
        this.alarms = new AlarmEventHandler(context, notifications, node.routedNetwork());
        this.handlers = handlers(context);
        if (config.sc().secureConnect() != null) {
            // The BACnet/SC link carries what the server adds to it: whichever role starts the node opens it here.
            this.sc = new ScServerLink(context, node);
            this.secureOpener = n -> sc.openSecureConnect();
            node.linkOpener(secureOpener);
        } else {
            this.sc = null;
            this.secureOpener = null;
        }
    }

    private Map<Integer, ConfirmedHandler> handlers(ServerContext context) {
        PropertyHandler properties = new PropertyHandler(context);
        ListElementHandler lists = new ListElementHandler(context);
        FileHandler files = new FileHandler(context);
        ObjectManagementHandler objects = new ObjectManagementHandler(context);
        return Map.ofEntries(
                Map.entry(ServiceChoice.READ_PROPERTY, properties::readProperty),
                Map.entry(ServiceChoice.READ_PROPERTY_MULTIPLE, properties::readPropertyMultiple),
                Map.entry(ServiceChoice.WRITE_PROPERTY, properties::writeProperty),
                Map.entry(ServiceChoice.WRITE_PROPERTY_MULTIPLE, properties::writePropertyMultiple),
                Map.entry(ServiceChoice.READ_RANGE, properties::readRange),
                Map.entry(ServiceChoice.SUBSCRIBE_COV, cov::subscribe),
                Map.entry(ServiceChoice.SUBSCRIBE_COV_PROPERTY, cov::subscribe),
                Map.entry(ServiceChoice.DEVICE_COMMUNICATION_CONTROL, devices::communicationControl),
                Map.entry(ServiceChoice.REINITIALIZE_DEVICE, devices::reinitialize),
                Map.entry(ServiceChoice.CREATE_OBJECT, objects::create),
                Map.entry(ServiceChoice.DELETE_OBJECT, objects::delete),
                Map.entry(ServiceChoice.ATOMIC_READ_FILE, files::atomicReadFile),
                Map.entry(ServiceChoice.ATOMIC_WRITE_FILE, files::atomicWriteFile),
                Map.entry(ServiceChoice.GET_EVENT_INFORMATION, alarms::eventInformation),
                Map.entry(ServiceChoice.GET_ALARM_SUMMARY, alarms::alarmSummary),
                Map.entry(ServiceChoice.GET_ENROLLMENT_SUMMARY, alarms::enrollmentSummary),
                Map.entry(ServiceChoice.ACKNOWLEDGE_ALARM, alarms::acknowledge),
                Map.entry(ServiceChoice.CONFIRMED_EVENT_NOTIFICATION, alarms::eventNotification),
                Map.entry(ServiceChoice.ADD_LIST_ELEMENT, lists::change),
                Map.entry(ServiceChoice.REMOVE_LIST_ELEMENT, lists::change),
                Map.entry(ServiceChoice.SUBSCRIBE_COV_PROPERTY_MULTIPLE, cov::subscribeMultiple),
                Map.entry(ServiceChoice.CONFIRMED_PRIVATE_TRANSFER, messages::privateTransfer),
                Map.entry(ServiceChoice.CONFIRMED_TEXT_MESSAGE, messages::textMessage),
                Map.entry(ServiceChoice.LIFE_SAFETY_OPERATION, messages::lifeSafetyOperation),
                Map.entry(ServiceChoice.CONFIRMED_AUDIT_NOTIFICATION, messages::auditNotification),
                Map.entry(ServiceChoice.AUDIT_LOG_QUERY, messages::auditLogQuery),
                Map.entry(ServiceChoice.AUTH_REQUEST, messages::authRequest));
    }

    /** A node for this server alone, from the server's own options. */
    /**
     * The read-only Network Port objects of a gateway (its BACnet/IP port, when the SC port object does not stand
     * for it, and its virtual-network port) or of a virtual device (its virtual-network port). None otherwise.
     */
    private static List<RoutingPortObject> routingPorts(DefaultBACnetNode node, ServerConfig config) {
        List<RoutingPortObject> ports = new java.util.ArrayList<>();
        int next = config.sc().networkPort() == null ? 1 : config.sc().networkPort().instance() + 1;
        if (node.isRouter()) {
            if (node.onIpv4()) {
                ports.add(new RoutingPortObject(next++, "BACnet/IP port",
                        RoutingPortObject.PROTOCOL_LEVEL_BACNET_APPLICATION,
                        () -> node.networkNumber().map(n -> n.number()).orElse(0),
                        () -> node.ipv4Port().map(a -> {
                            byte[] ip = a.address();
                            return new byte[] {ip[0], ip[1], ip[2], ip[3], (byte) (a.udpPort() >> 8),
                                (byte) a.udpPort()};
                        }).orElse(new byte[6]), node::ipv4Port, node::learnedRoutes));
            }
            int vnet = node.routedNetwork();
            ports.add(new RoutingPortObject(next, "virtual network " + vnet,
                    RoutingPortObject.PROTOCOL_LEVEL_PROTOCOL, () -> vnet, DefaultBACnetNode::routerMac, null,
                    List::of));
        } else if (node.isVirtual()) {
            int vnet = node.virtualNetworkNumber();
            ports.add(new RoutingPortObject(next, "virtual network " + vnet,
                    RoutingPortObject.PROTOCOL_LEVEL_BACNET_APPLICATION, () -> vnet, node::virtualMac, null, null));
        }
        return ports;
    }

    private static DefaultBACnetNode privateNode(ServerConfig c) {
        ServerLimits l = c.limits();
        return new DefaultBACnetNode(new NodeSettings(c.network(), c.timers(), c.execution(), c.sc().secureConnect(),
                c.identity(), tsmLimits(l), new NodeSettings.Rates(l.maxErrorRepliesPerSecond(), l.maxIAmPerSecond(),
                l.maxDiagnosticEventsPerSecond()), "bacnet-server-"));
    }

    /**
     * The bounds of the confirmed COV notifications on a node of the server's own: the defaults, with room for at
     * least one waiting notification of every subscription.
     */
    static TsmLimits tsmLimits(ServerLimits l) {
        return TsmLimits.defaults()
                .withMaxQueuedTotal(Math.max(TsmLimits.DEFAULT_MAX_QUEUED_TOTAL, l.maxCovSubscriptions()));
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------------

    @Override
    public void start() throws BACnetTransportException {
        synchronized (lifecycle) {
            if (state != State.NEW) {
                throw new IllegalStateException(state == State.RUNNING ? "server already running" : "server closed");
            }
            if (persistence != null) {
                persistence.restore(); // before any request, and before anything else starts
            }
            node.attachServer(role);
            try {
                node.start();
            } catch (BACnetTransportException | RuntimeException e) {
                node.detach(role);
                throw e;
            }
            if (config.sc().networkPort() != null) {
                database.networkPort().attach(sc.portSources());
            }
            boolean workers = true;
            if (node.sharedRequestExecutor() != null) {
                requests.startShared(node.sharedRequestExecutor()); // a virtual device: the network's request threads
            } else {
                workers = requests.start(threadFactory);
            }
            if (!workers || persistence != null && !persistence.start(threadFactory)) {
                requests.stop();
                node.detach(role);
                if (ownsNode) {
                    node.stop();
                }
                closeSecureLink();
                throw new IllegalStateException("thread factory returned null");
            }
            state = State.RUNNING;
            sweeper = scheduler.scheduleWithFixedDelay(this::sweep, 1, 1, TimeUnit.SECONDS);
        }
        diagnostics.emit(Kind.STATE_CHANGED, null, "server NEW -> RUNNING");
        if (config.announceOnStart()) {
            discovery.broadcastIAm();
        }
        notifications.start();
        database.schedules().start();
        database.logs().start();
        times.start();
    }

    /** A Schedule object wrote a member, or could not. */
    private void scheduledWrite(ScheduledWrite write) {
        if (write.failure().isEmpty()) {
            stats.scheduledWrites.increment();
        } else {
            stats.scheduledWritesFailed.increment();
            diagnostics.emit(Kind.SCHEDULED_WRITE_FAILED, null, write.schedule() + " to "
                    + write.target().deviceIdentifier().map(d -> d + " ").orElse("") + write.target().objectIdentifier()
                    + " " + write.target().propertyIdentifier().name() + " @" + write.priority().level() + ": "
                    + write.failure().get());
        }
        Consumer<ScheduledWrite> listener = config.access().scheduledWriteListener();
        if (listener != null) {
            alarms.callback(() -> listener.accept(write)); // in order with the write listener
        }
    }

    private void closeSecureLink() {
        if (sc != null) {
            sc.closeHub();
        }
    }

    /** The node's link while the server is not closed, or {@code null}. */
    private Link link() {
        return state == State.CLOSED ? null : node.link();
    }

    /**
     * Factory defaults: the certificate files are wiped and the pending changes dropped, the server is
     * closed and the store erases the persisted configuration. The application starts from a clean state afterwards.
     */
    @Override
    public void resetToFactoryDefaults() throws IOException {
        com.monindo.protocol.bacnet.server.ScPortStore store = database.networkPort().portStore();
        if (config.sc().networkPort() == null && persistence == null) {
            throw new IllegalStateException(
                    "only a device with a Network Port or a state store has factory defaults");
        }
        synchronized (lifecycle) {
            database.networkPort().wipePort();
        }
        close(false); // pending changes are dropped, not written
        try {
            if (store != null) {
                store.erase();
            }
        } finally {
            if (persistence != null) {
                persistence.erase();
            }
        }
    }

    @Override
    public void close() {
        close(true);
    }

    private void close(boolean writePending) {
        synchronized (lifecycle) {
            if (state == State.CLOSED) {
                return;
            }
            state = State.CLOSED;
            notifications.close();
            schedules.close();
            logs.close();
            times.close();
            if (sweeper != null) {
                sweeper.cancel(false);
            }
        }
        database.schedules().stop();
        node.detach(role);
        if (ownsNode) {
            node.stop();
        } else if (secureOpener != null) {
            node.releaseLinkOpener(secureOpener);
        }
        closeSecureLink();
        requests.stop();
        if (persistence != null) {
            persistence.close(writePending);
        }
        responses.clear();
        devices.close();
        segments.close();
        requestSegments.close();
        if (!ownsNode) {
            // The node goes on: free what the server's notifications hold.
            node.failAll(new BACnetClosedException("server closed"), tsmEvents);
        }
        cov.engine().clear();
        diagnostics.emit(Kind.STATE_CHANGED, null, "server -> CLOSED");
        if (ownsNode) {
            node.close();
        }
    }

    @Override
    public boolean isRunning() {
        return state == State.RUNNING;
    }

    @Override
    public DeviceIdentifier device() {
        return DeviceIdentifier.of(config.identity().instance());
    }

    @Override
    public InetSocketAddress localAddress() {
        InetSocketAddress bound = state == State.RUNNING ? node.boundAddress() : null;
        if (bound != null) {
            return bound;
        }
        return sc == null ? null : sc.hubAddress();
    }

    @Override
    public ServerStatistics statistics() {
        return stats.snapshot(cov.engine().active(), database.size());
    }

    @Override
    public CommunicationState communicationState() {
        return devices.communication();
    }

    @Override
    public void enableCommunication() {
        devices.setCommunication(CommunicationState.ENABLED, null, null, "enabled locally");
    }

    @Override
    public void sendWhoAmI(String serialNumber) {
        Objects.requireNonNull(serialNumber, "serialNumber");
        if (isRunning() && devices.communication() == CommunicationState.ENABLED) {
            discovery.broadcastWhoAmI(serialNumber);
        }
    }

    @Override
    public void sendTimeSynchronization() {
        times.sendNow();
    }

    @Override
    public CompletionStage<Void> broadcastYouAre(YouAreRequest request) {
        Objects.requireNonNull(request, "request");
        if (isRunning() && devices.communication() == CommunicationState.ENABLED) {
            discovery.broadcastYouAre(request);
        }
        return CompletableFuture.completedStage(null);
    }

    /** For tests: the object database, to drive its tick with a chosen time. */
    ObjectDatabase database() {
        return database;
    }

    /** For tests: the time master, to run its periodic work at a chosen time. */
    TimeSynchronizer times() {
        return times;
    }

    /** For tests: {@code true} when no password is configured or the configured one was overwritten. */
    boolean deviceControlPasswordCleared() {
        return devices.passwordCleared();
    }

    /** Periodic housekeeping (scheduler): polled logs, event delays, COV lifetimes and expired duplicate-cache entries. */
    /** The periodic work. A scheduled task that throws is never run again, so no failure leaves this method. */
    private void sweep() {
        guarded(database::tick); // trend logs and out-of-range Time_Delay
        guarded(() -> cov.engine().sweep());
        guarded(notifications::sweep);
        guarded(schedules::run);
        guarded(logs::run);
        guarded(times::run);
        guarded(() -> responses.sweep(System.nanoTime()));
    }

    private void guarded(Runnable task) {
        try {
            task.run();
        } catch (RuntimeException e) {
            failed("periodic work", e);
        }
    }

    private void failed(String what, RuntimeException e) {
        diagnostics.emit(Kind.CALLBACK_FAILURE, null, what + " failed: " + e.getClass().getSimpleName());
    }

    // ---- object database ----------------------------------------------------------------------------------------

    @Override
    public void addObject(LocalObject object) {
        database.add(object);
    }

    @Override
    public boolean removeObject(ObjectIdentifier object) {
        Objects.requireNonNull(object, "object");
        return database.remove(object);
    }

    @Override
    public List<ObjectIdentifier> objects() {
        return database.identifiers();
    }

    @Override
    public BACnetValue presentValue(ObjectIdentifier object) {
        return database.presentValue(object);
    }

    @Override
    public boolean outOfService(ObjectIdentifier object) {
        return database.outOfService(object);
    }

    @Override
    public void updatePresentValue(ObjectIdentifier object, BACnetValue value) {
        database.updatePresentValue(object, value);
    }

    @Override
    public void command(ObjectIdentifier object, BACnetValue value, Priority priority) {
        database.command(object, value, priority);
    }

    @Override
    public void setOutOfService(ObjectIdentifier object, boolean outOfService) {
        database.setOutOfService(object, outOfService);
    }

    @Override
    public void setReliability(ObjectIdentifier object, int reliability) {
        database.setReliability(object, reliability);
    }

    @Override
    public void updateFeedbackValue(ObjectIdentifier object, BACnetValue value) {
        database.updateFeedbackValue(object, value);
    }

    @Override
    public void setOverridden(ObjectIdentifier object, boolean overridden) {
        database.setOverridden(object, overridden);
    }

    @Override
    public boolean logRecord(ObjectIdentifier trendLog, Instant time, BACnetValue value) {
        return database.logs().logRecord(trendLog, local(time), value);
    }

    @Override
    public boolean logRecord(ObjectIdentifier trendLog, Instant time, BACnetValue value, boolean inAlarm,
                             boolean fault, boolean overridden, boolean outOfService) {
        return database.logs().logRecord(trendLog, local(time), value,
                new BACnetValue.BitString(inAlarm, fault, overridden, outOfService));
    }

    @Override
    public boolean logRecord(ObjectIdentifier trendLogMultiple, Instant time, List<BACnetValue> values) {
        return database.logs().logRecord(trendLogMultiple, local(time), values);
    }

    @Override
    public BACnetValue property(ObjectIdentifier object, PropertyIdentifier property) {
        return database.addedProperty(object, property);
    }

    @Override
    public void setProperty(ObjectIdentifier object, PropertyIdentifier property, BACnetValue value) {
        database.setAddedProperty(object, property, value);
    }

    @Override
    public byte[] fileContent(ObjectIdentifier file) {
        return database.files().fileContent(file);
    }

    @Override
    public void setFileContent(ObjectIdentifier file, byte[] content) {
        database.files().setFileContent(file, content);
    }

    @Override
    public void setEventState(ObjectIdentifier object, EventState state, Instant time) {
        database.events().setEventState(object, state, local(time));
    }

    @Override
    public boolean issueAlert(ObjectIdentifier alertEnrollment, ObjectIdentifier source, long extendedEventType,
                              List<ExtendedNotificationParameter> parameters) {
        return database.events().issueAlert(alertEnrollment, source, extendedEventType, List.copyOf(parameters));
    }

    private LocalDateTime local(Instant time) {
        return LocalDateTime.ofInstant(Objects.requireNonNull(time, "time"), zone);
    }

    // ---- receive path (receive thread) --------------------------------------------------------------------------

    /** A UDP datagram as the node receives it (tests). */
    void onDatagram(byte[] data, int length, InetSocketAddress udpSource) {
        node.onDatagram(data, length, udpSource);
    }

    private final class Role implements ServerRole {
        @Override
        public void datagramReceived() {
            stats.datagramsReceived.increment();
        }

        @Override
        public void datagramDropped() {
            stats.datagramsDropped.increment();
        }

        @Override
        public void drop(Kind kind, BACnetAddress peer, String detail) {
            DefaultBACnetServer.this.drop(kind, peer, detail);
        }

        @Override
        public void networkError(BACnetAddress peer, String detail) {
            stats.networkErrors.increment();
            diagnostics.emit(Kind.NETWORK_ERROR, peer, detail);
        }

        @Override
        public void openFailed() {
            stats.networkErrors.increment();
        }

        @Override
        public void stateChanged(String detail) {
            diagnostics.emit(Kind.STATE_CHANGED, null, detail);
        }

        @Override
        public void bvlcNak(int code, BACnetAddress to) {
            outbox.sendLimited(BvlcCodec.result(code), to);
        }

        @Override
        public boolean peerAllowed(InetSocketAddress source) {
            return DefaultBACnetServer.this.peerAllowed(source);
        }

        @Override
        public boolean filtersPeers() {
            return config.peerFilter() != null;
        }

        @Override
        public void confirmedRequest(BACnetAddress source, Apdu.ConfirmedRequest request) {
            onConfirmedRequest(source, request);
        }

        @Override
        public void unconfirmedRequest(BACnetAddress source, Apdu.UnconfirmedRequest request) {
            onUnconfirmedRequest(source, request, Reach.BROADCAST);
        }

        @Override
        public void unconfirmedRequest(BACnetAddress source, Apdu.UnconfirmedRequest request, Reach reach) {
            onUnconfirmedRequest(source, request, reach);
        }

        @Override
        public boolean takesEventNotifications() {
            return database.events().takesRemote();
        }

        @Override
        public void segmentAck(BACnetAddress source, Apdu.SegmentAck ack) {
            segments.onSegmentAck(source, ack);
        }

        @Override
        public void requesterAbort(BACnetAddress source, int invokeId) {
            segments.onAbort(source, invokeId);
            requestSegments.onAbort(source, invokeId);
        }

        @Override
        public void routerAnnounced(BACnetAddress router, List<Integer> networks) {
            if (bindings.routerAnnounced(router, networks)) {
                notifications.addressLearned();
                schedules.run();
                logs.run();
                times.addressLearned();
            }
        }

        @Override
        public TsmEvents tsmEvents() {
            return tsmEvents;
        }

        @Override
        public void nodeClosing() {
            close();
        }
    }

    private boolean peerAllowed(InetSocketAddress source) {
        if (config.peerFilter() == null) {
            return true;
        }
        try {
            return config.peerFilter().test(source);
        } catch (RuntimeException e) {
            stats.listenerFailures.increment();
            return false;
        }
    }

    private void drop(Kind kind, BACnetAddress peer, String detail) {
        stats.datagramsDropped.increment();
        diagnostics.emit(kind, peer, detail);
    }

    private void onConfirmedRequest(BACnetAddress source, Apdu.ConfirmedRequest c) {
        if (c.segmented()) {
            receiveSegment(source, c);
            return;
        }
        if (!admit(source, c)) {
            overwriteParameters(c); // not queued: execute() will not overwrite them
        }
    }

    /** One segment of a request: once complete, the request is admitted as if it had come in one APDU. */
    private void receiveSegment(BACnetAddress source, Apdu.ConfirmedRequest c) {
        if (limits.maxSegmentedRequests() == 0) {
            stats.requestsRejected.increment();
            outbox.reply(source, abort(c, AbortReason.SEGMENTATION_NOT_SUPPORTED), true);
        } else if (!segments.isActive(source, c.invokeId())) {
            Apdu.ConfirmedRequest whole = requestSegments.receive(source, c);
            if (whole != null) {
                onConfirmedRequest(source, whole);
            }
        }
        overwriteParameters(c);
    }

    /**
     * Overwrites the parameters of a DeviceCommunicationControl or ReinitializeDevice request, which may carry a
     * password. The response cache holds its own copy and overwrites it.
     */
    private void overwriteParameters(Apdu.ConfirmedRequest c) {
        if (c.serviceChoice() == ServiceChoice.DEVICE_COMMUNICATION_CONTROL
                || c.serviceChoice() == ServiceChoice.REINITIALIZE_DEVICE) {
            Arrays.fill(c.parameters(), (byte) 0);
            Consumer<byte[]> probe = overwrittenParameters;
            if (probe != null) {
                probe.accept(c.parameters());
            }
        }
    }

    /** Given each device-control request's parameters once overwritten; null in production. */
    private volatile Consumer<byte[]> overwrittenParameters;

    /** Run on the worker after each single-datagram answer is sent, before its after-action; null in production. */
    private volatile Runnable answerSent;

    /** Test hook: {@code hook} runs after each single-datagram answer is sent, before what follows the answer. */
    void onAnswerSent(Runnable hook) {
        answerSent = hook;
    }

    /** Test hook: {@code probe} receives each device-control request's parameters once overwritten. */
    void onParametersOverwritten(Consumer<byte[]> probe) {
        overwrittenParameters = probe;
    }

    /** Answers a duplicate, drops, or queues the request; true when it was queued for {@link #execute}. */
    private boolean admit(BACnetAddress source, Apdu.ConfirmedRequest c) {
        if (segments.isActive(source, c.invokeId())) {
            stats.duplicateRequests.increment();
            return false;
        }
        ResponseCache.Lookup seen = responses.check(source, c.invokeId(), c.serviceChoice(), c.parameters(),
                System.nanoTime(), config.reexecuteSegmentedReads() && repeatableRead(c.serviceChoice()));
        switch (seen.verdict()) {
            case IN_PROGRESS -> {
                stats.duplicateRequests.increment();
                return false;
            }
            case REPLAY -> {
                // A replay costs no execution but is still an answer: a spoofed source resending one invoke id must
                // not get the cached answer at line rate (reflection). Errors are held to the error-reply
                // rate; other answers take a request token, so the request rate bounds every answer sent.
                stats.duplicateRequests.increment();
                if (seen.error()) {
                    outbox.sendLimited(seen.answer(), source);
                } else if (requestLimiter.tryAcquire()) {
                    outbox.send(source, seen.answer());
                } else {
                    stats.requestsDropped.increment();
                    diagnostics.emit(Kind.RATE_LIMITED, source, "replayed answer rate limit");
                }
                return false;
            }
            case SEGMENTED -> {
                // Answered in segments, which are not kept, and not to be executed twice: refuse with the
                // Abort a fresh execution would give for this request's header, rather than stay silent.
                stats.duplicateRequests.increment();
                stats.requestsRejected.increment();
                AbortReason refusal = segmentRefusal(c, seen.segmentedLength());
                outbox.reply(source, abort(c, refusal == null ? AbortReason.OUT_OF_RESOURCES : refusal), true);
                return false;
            }
            case NEW -> {
                // executed below
            }
        }
        if (!requestLimiter.tryAcquire()) {
            responses.forget(source, c.invokeId());
            stats.requestsDropped.increment();
            diagnostics.emit(Kind.RATE_LIMITED, source, "request rate limit");
            return false;
        }
        if (!requests.offer(source, callsApplication(c.serviceChoice()), () -> execute(source, c))) {
            responses.forget(source, c.invokeId());
            stats.requestsDropped.increment();
            diagnostics.emit(Kind.OVERLOAD, source, "request queue full");
            return false;
        }
        return true;
    }

    private void onUnconfirmedRequest(BACnetAddress source, Apdu.UnconfirmedRequest u, Reach reach) {
        try {
            switch (u.serviceChoice()) {
                case ServiceChoice.WHO_IS -> discovery.onWhoIs(source, DiscoveryCodec.decodeWhoIs(u.parameters(), decodeLimits));
                case ServiceChoice.WHO_HAS -> discovery.onWhoHas(source, DiscoveryCodec.decodeWhoHas(u.parameters(),
                        decodeLimits));
                case ServiceChoice.TIME_SYNCHRONIZATION, ServiceChoice.UTC_TIME_SYNCHRONIZATION ->
                        devices.onTimeSync(source, DeviceManagementCodec.decodeTimeSynchronization(u.parameters(), decodeLimits),
                                u.serviceChoice() == ServiceChoice.UTC_TIME_SYNCHRONIZATION);
                case ServiceChoice.I_AM -> {
                    if (bindings.deviceAnnounced(source, DiscoveryCodec.decodeIAm(u.parameters(), decodeLimits))) {
                        notifications.addressLearned();
                        schedules.run();
                        logs.run();
                        times.addressLearned();
                    }
                }
                case ServiceChoice.UNCONFIRMED_EVENT_NOTIFICATION ->
                        alarms.onEventNotification(source, u.parameters(), reach);
                // I-Have, COV notifications and unknown services are not served.
                default -> messages.onUnconfirmed(source, u);
            }
        } catch (DecodeException e) {
            // Malformed unconfirmed requests are discarded without an answer.
            drop(Kind.MALFORMED_DATAGRAM, source, ServiceChoice.unconfirmedName(u.serviceChoice()) + ": "
                    + e.getMessage());
        }
    }

    // ---- request workers ----------------------------------------------------------------------------------------

    /**
     * The services that change nothing and call no application code, so that executing one twice is harmless. An
     * allow list: a service is added only after its handler is checked for both.
     */
    static boolean repeatableRead(int service) {
        return service == ServiceChoice.READ_PROPERTY || service == ServiceChoice.READ_PROPERTY_MULTIPLE
                || service == ServiceChoice.READ_RANGE || service == ServiceChoice.ATOMIC_READ_FILE
                || service == ServiceChoice.GET_EVENT_INFORMATION || service == ServiceChoice.GET_ALARM_SUMMARY
                || service == ServiceChoice.GET_ENROLLMENT_SUMMARY;
    }

    /** The services that ask a policy before they act, and event notifications: they run in order per peer. */
    private static boolean callsApplication(int service) {
        return service == ServiceChoice.WRITE_PROPERTY || service == ServiceChoice.WRITE_PROPERTY_MULTIPLE
                || service == ServiceChoice.DEVICE_COMMUNICATION_CONTROL || service == ServiceChoice.REINITIALIZE_DEVICE
                || service == ServiceChoice.CREATE_OBJECT || service == ServiceChoice.DELETE_OBJECT
                || service == ServiceChoice.ATOMIC_WRITE_FILE || service == ServiceChoice.ACKNOWLEDGE_ALARM
                || service == ServiceChoice.ADD_LIST_ELEMENT || service == ServiceChoice.REMOVE_LIST_ELEMENT
                || service == ServiceChoice.CONFIRMED_PRIVATE_TRANSFER
                || service == ServiceChoice.CONFIRMED_TEXT_MESSAGE || service == ServiceChoice.LIFE_SAFETY_OPERATION
                || service == ServiceChoice.CONFIRMED_AUDIT_NOTIFICATION || service == ServiceChoice.AUDIT_LOG_QUERY
                || service == ServiceChoice.AUTH_REQUEST || service == ServiceChoice.CONFIRMED_EVENT_NOTIFICATION;
    }

    /** Executes one confirmed request and sends its answer. Never throws. */
    private void execute(BACnetAddress source, Apdu.ConfirmedRequest c) {
        Answer answer;
        try {
            answer = dispatch(source, c);
        } catch (DecodeException e) {
            // an undecodable confirmed request is always answered. Its parameters are reported before they are
            // overwritten below.
            String detail = ServiceChoice.confirmedName(c.serviceChoice()) + ": " + e.getMessage();
            diagnostics.emit(Kind.MALFORMED_DATAGRAM, source, node.reportedParameters(Kind.MALFORMED_DATAGRAM, source,
                    detail, FrameRedaction.ServicePdu.CONFIRMED_REQUEST, c.serviceChoice(), c.parameters()));
            answer = Answer.of(new Apdu.Reject(c.invokeId(), (int) e.rejectReason().value()));
        } catch (EncodeException e) {
            answer = Answer.of(abort(c, c.segmentedResponseAccepted() ? AbortReason.BUFFER_OVERFLOW
                    : AbortReason.SEGMENTATION_NOT_SUPPORTED));
        } catch (RuntimeException e) {
            diagnostics.emit(Kind.CALLBACK_FAILURE, source, "request failed: " + e.getClass().getSimpleName());
            answer = Answer.of(abort(c, AbortReason.OTHER));
        }
        if (answer != Answer.NONE) { // else the request stays in progress: a retransmission is ignored
            deliver(source, c, answer);
        }
        overwriteParameters(c);
    }

    /**
     * The answer of a request whose commit ended after its timeout: sent only within the duplicate window, and only if
     * the peer did not use the invoke id for another request meanwhile.
     */
    private void sendLate(BACnetAddress source, Apdu.ConfirmedRequest c, long startedNanos, Answer answer) {
        long now = System.nanoTime();
        if (state == State.RUNNING && devices.communication() != CommunicationState.DISABLED
                && now - startedNanos < answerWindowNanos
                && responses.awaiting(source, c.invokeId(), c.serviceChoice(), c.parameters(), now)) {
            deliver(source, c, answer);
        }
    }

    private static Apdu.Abort abort(Apdu.ConfirmedRequest c, AbortReason reason) {
        return new Apdu.Abort(true, c.invokeId(), (int) reason.value());
    }

    private Answer dispatch(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        ConfirmedHandler handler = handlers.get(c.serviceChoice());
        if (handler != null) {
            return handler.handle(source, c);
        }
        // a service this server does not execute.
        diagnostics.emit(Kind.REQUEST_REJECTED, source, "confirmed service "
                + ServiceChoice.confirmedName(c.serviceChoice()));
        return Answer.of(new Apdu.Reject(c.invokeId(), (int) RejectReason.UNRECOGNIZED_SERVICE.value()));
    }

    /** Sends the answer: one datagram, a segmented response, or an Abort when it cannot be sent. */
    private void deliver(BACnetAddress source, Apdu.ConfirmedRequest c, Answer answer) {
        stats.requestsServed.increment();
        if (answer.complexParameters() == null) {
            Apdu apdu = answer.apdu();
            boolean error = apdu instanceof Apdu.Reject || apdu instanceof Apdu.Abort;
            byte[] datagram = Frames.unicast(source, false, apdu);
            if (error) {
                stats.requestsRejected.increment();
                responses.complete(source, c.invokeId(), datagram, true);
                outbox.sendLimited(datagram, source);
            } else {
                responses.complete(source, c.invokeId(), datagram, false);
                outbox.send(source, datagram);
            }
            Runnable sent = answerSent;
            if (sent != null) {
                sent.run();
            }
            if (answer.after() != null) {
                answer.after().run();
            }
            return;
        }
        byte[] params = answer.complexParameters();
        int maxApdu = ServiceHandler.maxApdu(c);
        if (ServiceHandler.COMPLEX_ACK_HEADER + params.length <= maxApdu) {
            byte[] datagram = Frames.unicast(source, false,
                    new Apdu.ComplexAck(false, false, c.invokeId(), 0, 0, c.serviceChoice(), params));
            responses.complete(source, c.invokeId(), datagram, false);
            outbox.send(source, datagram);
            return;
        }
        AbortReason refusal = segmentRefusal(c, params.length);
        if (refusal == null) {
            if (segments.start(source, c.invokeId(), c.serviceChoice(), params, maxApdu)) {
                stats.segmentedResponses.increment();
                responses.completeSegmented(source, c.invokeId(), params.length);
                return;
            }
            refusal = AbortReason.OUT_OF_RESOURCES;
            diagnostics.emit(Kind.OVERLOAD, source, "too many segmented responses");
        }
        stats.requestsRejected.increment();
        byte[] datagram = Frames.unicast(source, false, abort(c, refusal));
        // The Abort depends on this request's header (max-APDU, segmented response accepted, max-segments), which a
        // duplicate may change: record the answer's length, as for a segmented answer, so that a duplicate is refused
        // for the header it carries rather than replayed this Abort.
        responses.completeSegmented(source, c.invokeId(), params.length);
        outbox.sendLimited(datagram, source);
    }

    /**
     * Why ComplexACK parameters of {@code length} octets, too long for one APDU, cannot be sent in segments to the
     * requester of {@code c}; {@code null} when they can.
     */
    private AbortReason segmentRefusal(Apdu.ConfirmedRequest c, int length) {
        int maxApdu = ServiceHandler.maxApdu(c);
        if (ServiceHandler.COMPLEX_ACK_HEADER + length <= maxApdu) {
            return null;
        }
        if (!c.segmentedResponseAccepted()) {
            return AbortReason.SEGMENTATION_NOT_SUPPORTED;
        }
        int needed = SegmentSender.segmentCount(length, maxApdu - SegmentSender.SEGMENT_HEADER);
        int peerMax = ApduCodec.maxSegments(c.maxSegmentsCode());
        int allowed = Math.min(limits.maxSegmentsPerResponse(), peerMax == 0 ? Integer.MAX_VALUE : peerMax);
        return needed > allowed ? AbortReason.BUFFER_OVERFLOW : null;
    }

    // ---- plumbing -----------------------------------------------------------------------------------------------

    private final class SegmentReceiverOutput implements SegmentReceiver.Output {
        @Override
        public void acknowledge(BACnetAddress to, byte[] datagram) {
            outbox.send(to, datagram);
        }

        @Override
        public void abort(BACnetAddress to, byte[] datagram, String why) {
            stats.requestsRejected.increment();
            diagnostics.emit(Kind.SEGMENTATION_FAILURE, to, why);
            outbox.sendLimited(datagram, to);
        }
    }

    private final class NotificationEvents implements TsmEvents {
        @Override
        public void retry(BACnetAddress peer, int attempt) {
            // counted with the final outcome
        }

        @Override
        public void timeout(BACnetAddress peer) {
            // reported by the notification's completion
        }

        @Override
        public void unsolicitedResponse(BACnetAddress peer, String what) {
            diagnostics.emit(Kind.UNSOLICITED_RESPONSE, peer, what);
        }

        @Override
        public void serviceMismatch(BACnetAddress peer, int expected, int received) {
            diagnostics.emit(Kind.SERVICE_MISMATCH, peer, "expected service " + expected + ", got " + received);
        }

        @Override
        public void segmentationFailure(BACnetAddress peer, String what) {
            diagnostics.emit(Kind.SEGMENTATION_FAILURE, peer, what);
        }

        @Override
        public void breaker(BACnetAddress peer, boolean open) {
            diagnostics.emit(Kind.BREAKER, peer, open ? "subscriber skipped after repeated timeouts"
                    : "subscriber tried again");
        }

        @Override
        public void overload(BACnetAddress peer, String what) {
            diagnostics.emit(Kind.OVERLOAD, peer, what);
        }

        @Override
        public void sent() {
            stats.datagramsSent.increment();
        }

        @Override
        public void sendFailed(BACnetAddress peer, Exception e) {
            stats.networkErrors.increment();
            diagnostics.emit(Kind.NETWORK_ERROR, peer, "send failed: " + e.getClass().getSimpleName());
        }
    }
}
