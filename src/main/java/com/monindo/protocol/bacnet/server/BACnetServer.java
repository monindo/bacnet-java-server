package com.monindo.protocol.bacnet.server;

import java.util.function.Function;
import java.util.Optional;
import com.monindo.protocol.bacnet.server.internal.ServiceHandlers;
import com.monindo.protocol.bacnet.support.AnomalyReports;
import com.monindo.protocol.bacnet.type.WhoAmIRequest;
import com.monindo.protocol.bacnet.type.YouAreRequest;
import com.monindo.protocol.bacnet.type.WriteGroupRequest;
import com.monindo.protocol.bacnet.type.TextMessage;
import com.monindo.protocol.bacnet.type.PrivateTransfer;
import com.monindo.protocol.bacnet.type.LifeSafetyOperationRequest;
import com.monindo.protocol.bacnet.type.AuthResponse;
import com.monindo.protocol.bacnet.type.AuthRequest;
import com.monindo.protocol.bacnet.type.AuditNotificationRequest;
import com.monindo.protocol.bacnet.type.ExtendedNotificationParameter;
import com.monindo.protocol.bacnet.type.AuditLogQueryRequest;
import com.monindo.protocol.bacnet.type.AuditLogQueryAck;
import java.util.ArrayList;
import com.monindo.protocol.bacnet.PropertyIdentifier;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetTransportException;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.SecureConnect;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.DeviceIdentifier;
import com.monindo.protocol.bacnet.EventState;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.Priority;
import com.monindo.protocol.bacnet.apdu.Password;

import com.monindo.protocol.bacnet.diagnostics.DiagnosticListener;
import com.monindo.protocol.bacnet.server.ServerStatistics;
import com.monindo.protocol.bacnet.server.internal.DefaultBACnetServer;
import com.monindo.protocol.bacnet.server.internal.ServerConfig;
import com.monindo.protocol.bacnet.node.BACnetNode;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import com.monindo.protocol.bacnet.node.internal.DeviceIdentity;
import com.monindo.protocol.bacnet.node.internal.NodeSettings;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * A BACnet server: it serves a Device object and the objects of the application to the BACnet network.
 *
 * {@snippet class=JavadocSnippetsTest region=quick-start}
 *
 * <h2 id="lifecycle">Lifecycle</h2>
 * Make a server with {@link #builder()}, and add its objects with {@link #addObject(LocalObject)}.
 * {@link #start()} opens the socket and serves the requests. Then the application gives the values of its process:
 * {@link #updatePresentValue(ObjectIdentifier, BACnetValue)} for an input, and
 * {@link #presentValue(ObjectIdentifier)} to read what the network commanded on an output. {@link #close()} stops
 * the server; it cannot start again.
 *
 * <p>The server runs on BACnet/IP by default. {@link Builder#bindAddress(InetAddress)} with an IPv6 address makes a
 * BACnet/IPv6 server, and {@link Builder#secureConnect(SecureConnect)} a BACnet/SC server.
 * {@link Builder#node(BACnetNode)} shares the socket and the Device identity with a client of the same application.
 *
 * <h2 id="security">What the network can do</h2>
 * The server answers reads, Who-Is, Who-Has and COV subscriptions. It refuses each request that changes something,
 * until the application installs a policy or a handler for it:
 *
 * <table class="striped">
 *   <caption>Requests that change the device</caption>
 *   <thead>
 *     <tr><th scope="col">Request</th><th scope="col">Allow it with</th></tr>
 *   </thead>
 *   <tbody>
 *     <tr><th scope="row">WriteProperty, WritePropertyMultiple</th>
 *         <td>{@link Builder#writePolicy(WritePolicy)}, and {@link Builder#writeHandler(WriteHandler)} to carry out
 *         a write before it is answered</td></tr>
 *     <tr><th scope="row">DeviceCommunicationControl, ReinitializeDevice</th>
 *         <td>{@link Builder#deviceControlPolicy(DeviceControlPolicy)}, and
 *         {@link Builder#reinitializeHandler(Consumer)} to restart</td></tr>
 *     <tr><th scope="row">CreateObject, DeleteObject</th>
 *         <td>{@link Builder#objectManagementPolicy(ObjectManagementPolicy)}</td></tr>
 *     <tr><th scope="row">AddListElement, RemoveListElement</th>
 *         <td>{@link Builder#listElementPolicy(ListElementPolicy)}</td></tr>
 *     <tr><th scope="row">AtomicWriteFile</th><td>{@link Builder#fileWritePolicy(FileWritePolicy)}</td></tr>
 *     <tr><th scope="row">AcknowledgeAlarm</th>
 *         <td>{@link Builder#alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy)}</td></tr>
 *     <tr><th scope="row">PrivateTransfer, text messages, LifeSafetyOperation, audit, AuthRequest</th>
 *         <td>the handler of the service in {@link Builder}</td></tr>
 *   </tbody>
 * </table>
 *
 * <p>The network can never write Object_Identifier, Object_Type, Object_Name, or a property that the model marks
 * read-only. The server checks the datatype and the range of each value before it commits it, and reports each
 * write that it commits or refuses as a diagnostic event. The server never restarts anything itself.
 *
 * <p>BACnet/IP has no authentication: anyone on the network can send a request, with any source address. Protect the
 * network with segmentation and a firewall, and see {@link Builder#peerFilter(Predicate)}.
 *
 * <h2 id="threads">Threads</h2>
 * One receive thread decodes the datagrams, and puts the confirmed requests in a bounded queue. Request workers
 * ({@link ServerLimits#maxConcurrentRequests()}) execute them, ask the policies and the {@link WriteHandler}, and send
 * the answers. The requests that ask a policy run in order for one peer, and never take all workers: a slow policy or
 * write handler does not delay the reads. A
 * scheduler runs the timers of segments and COV subscriptions. The callback executor runs the listeners one at a time,
 * in order, and the diagnostic events one at a time on their own: a slow listener delays the next listener call, not
 * the requests. The server never shuts down an executor that the application gives.
 *
 * <p>The methods that change objects, such as {@link #updatePresentValue(ObjectIdentifier, BACnetValue)} and
 * {@link #command(ObjectIdentifier, BACnetValue, Priority)}, are thread-safe. Call them before or after
 * {@link #start()}; they cause COV notifications.
 *
 * @spec https://bacnet.org/ ANSI/ASHRAE Standard 135-2020, BACnet: A Data Communication Protocol for Building
 *       Automation and Control Networks
 */
public interface BACnetServer extends AutoCloseable {

    /**
     * Makes a builder of a server.
     *
     * @return a new builder
     */
    static Builder builder() {
        return new Builder();
    }

    /**
     * Binds the UDP socket, starts serving and, unless disabled, broadcasts one I-Am. With a
     * {@link Builder#stateStore(StateStore) state store}, the stored states are first loaded into the objects added so
     * far; add every object before this call. Read {@code presentValue(..)} afterwards to drive the process.
     *
     * @throws BACnetTransportException if the socket cannot be bound
     * @throws IllegalStateException    if the server was closed or is already running
     * @throws java.io.UncheckedIOException if the state store cannot be loaded or holds too many states; the server is
     *                                  not started
     */
    void start() throws BACnetTransportException;

    /** Stops serving and releases every resource; terminal. Idempotent. */
    @Override
    void close();

    /**
     * Returns a BACnet/SC device to its factory defaults (135-2020cc, 12.56): the certificate files of the
     * Network Port are wiped, pending changes dropped, the server is closed and {@link ScPortStore#erase()} removes
     * the persisted configuration. {@link StateStore#erase()} removes the stored object states. The library restarts
     * nothing: the application builds a new server from its defaults. Local API only: it is not reachable from the
     * network.
     *
     * @throws IllegalStateException if the server has neither a Network Port nor a state store
     * @throws java.io.IOException   if a store cannot erase, or a commit is still running; the server is closed anyway
     */
    void resetToFactoryDefaults() throws java.io.IOException;

    /**
     * Whether the server serves requests.
     *
     * @return {@code true} after {@link #start()}, until {@link #close()}
     */
    boolean isRunning();

    /**
     * The Device object's identifier.
     *
     * @return the identifier of the Device object
     */
    DeviceIdentifier device();

    /**
     * The bound local address, or {@code null} when not running. On BACnet/SC: the hub function's listening address,
     * {@code null} when the server has no hub function.
     *
     * @return the address, or {@code null}
     */
    InetSocketAddress localAddress();

    /**
     * The statistics of the server, since it was built.
     *
     * @return a copy of the counters at the time of the call
     */
    ServerStatistics statistics();

    /**
     * The communication state set by DeviceCommunicationControl: {@link CommunicationState#ENABLED}
     * unless a permitted request disabled it.
     *
     * @return the state
     */
    CommunicationState communicationState();

    /**
     * Re-enables communication locally, whatever a DeviceCommunicationControl set, and cancels its time duration.
     * For an application that must recover the device without the network.
     */
    void enableCommunication();

    /**
     * Broadcasts one Who-Am-I with the vendor identifier, the model name and this serial number, so that a
     * configuration tool can answer with You-Are (see {@link Builder#youAreListener}). Nothing is sent while the
     * server is not running or communication is not enabled.
     *
     * @param serialNumber the serial number of this device
     * @throws NullPointerException if {@code serialNumber} is null
     */
    void sendWhoAmI(String serialNumber);

    /**
     * Sends the time to each recipient of the {@linkplain Builder#timeMaster time master} now, for example after the
     * application set the clock. The periodic messages do not change. The call does not wait: the search for the address of
     * a device goes on after it, for 30 s at most. Nothing is sent while the server is not running or communication is not
     * enabled.
     *
     * @throws IllegalStateException if the server was built without {@link Builder#timeMaster}
     */
    void sendTimeSynchronization();

    /**
     * Broadcasts one You-Are, which assigns a device identifier or a MAC address to the device with this vendor,
     * model and serial number. It answers a Who-Am-I that {@link Builder#whoAmIListener} reported. Nothing is sent
     * while the server is not running or communication is not enabled.
     *
     * @param request the device, and the identifier or the MAC address that it gets
     * @return a stage that completes once the datagram is handed to the network, or when nothing is sent
     * @throws NullPointerException if {@code request} is null
     */
    CompletionStage<Void> broadcastYouAre(YouAreRequest request);

    // ---- object database --------------------------------------------------------------------------------------

    /**
     * Adds an object. Database_Revision is incremented.
     *
     * @param object the object
     * @throws IllegalArgumentException if its identifier or name is already used
     * @throws IllegalStateException    if {@link ServerLimits#maxObjects()} is reached
     */
    void addObject(LocalObject object);

    /**
     * Removes an object and its COV subscriptions; {@code false} if it was not there. The Device object stays.
     *
     * @param object the object
     * @return {@code true} if the server removed the object
     */
    boolean removeObject(ObjectIdentifier object);

    /**
     * The identifiers of the objects served, the Device object first.
     *
     * @return the identifiers, in an unmodifiable list
     */
    List<ObjectIdentifier> objects();

    /**
     * The current Present_Value of an object. A {@linkplain LocalObject#schedule Schedule object} calculates it, also
     * before {@link #start()}; for a {@linkplain LocalObject#calendar Calendar object} it is a
     * {@link BACnetValue.Bool}.
     *
     * @param object the object
     * @return the Present_Value
     * @throws IllegalArgumentException if the object is unknown
     */
    BACnetValue presentValue(ObjectIdentifier object);

    /**
     * The current Out_Of_Service of an object.
     *
     * @param object the object
     * @return the Out_Of_Service
     * @throws IllegalArgumentException if the object is unknown
     */
    boolean outOfService(ObjectIdentifier object);

    /**
     * Sets the value an input measures, or the Present_Value of a non-commandable value object. While an input is out
     * of service, the measured value is kept and Present_Value stays as the network set it. A
     * {@linkplain LocalObject#schedule Schedule object} takes a value only while it is out of service, and writes it to
     * its members.
     *
     * @param object the object
     * @param value  the new value
     * @throws IllegalArgumentException if the object is unknown or the value has the wrong datatype or range
     * @throws IllegalStateException    for a commandable object (use {@link #command}), and for a Schedule object that
     *                                  is in service
     */
    void updatePresentValue(ObjectIdentifier object, BACnetValue value);

    /**
     * Commands a commandable object locally: writes {@code value} into slot {@code priority} of its priority array,
     * or clears the slot when {@code value} is {@link BACnetValue.Null}.
     *
     * @param object the object
     * @param value    the value, or {@link BACnetValue.Null} to clear the slot
     * @param priority the slot of the priority array
     * @throws IllegalArgumentException if the object is unknown or the value has the wrong datatype or range
     * @throws IllegalStateException    if the object is not commandable
     */
    void command(ObjectIdentifier object, BACnetValue value, Priority priority);

    /**
     * Sets Out_Of_Service. Clearing it on an input restores the measured value. A
     * {@linkplain LocalObject#notificationForwarder Notification Forwarder} that is out of service forwards nothing. A
     * {@linkplain LocalObject#schedule Schedule object} that is out of service keeps its Present_Value until somebody
     * writes one, and calculates it again when it is back in service.
     *
     * @param object the object
     * @param outOfService the new Out_Of_Service
     * @throws IllegalArgumentException if the object is unknown
     */
    void setOutOfService(ObjectIdentifier object, boolean outOfService);

    /**
     * Sets Reliability (BACnetReliability; 0 = no-fault-detected). Any other value sets the fault flag of
     * Status_Flags. An object with event reporting then goes to the event state {@code fault}, and back to
     * {@code normal} with 0; its event algorithm does not run during the fault.
     *
     * @param object the object
     * @param reliability the BACnetReliability number, 0 to 65535
     * @throws IllegalArgumentException if the object is unknown, or the number is out of range
     */
    void setReliability(ObjectIdentifier object, int reliability);

    /**
     * Gives the Feedback_Value of an output built with {@link LocalObject.Builder#commandFailure}: the state that the
     * equipment really has. The object is in alarm when it differs from the Present_Value for the time delay. Until
     * the first call, also after a restart, the server does not compare, and Feedback_Value reads as the
     * Present_Value.
     *
     * @param object the object
     * @param value  the feedback, with the datatype and the range of the Present_Value
     * @throws IllegalArgumentException if the object is unknown or was built without {@code commandFailure}, or if the
     *                                  value does not fit
     */
    void updateFeedbackValue(ObjectIdentifier object, BACnetValue value);

    /**
     * Sets the overridden flag of Status_Flags (a local override of the physical point).
     *
     * @param object the object
     * @param overridden {@code true} if a local override sets the physical point
     * @throws IllegalArgumentException if the object is unknown
     */
    void setOverridden(ObjectIdentifier object, boolean overridden);

    /**
     * Adds a record to a Trend Log's Log_Buffer, with the time it was taken (converted to the local time of the
     * server's clock). A full buffer drops its oldest record, unless the log was built with Stop_When_Full; a log
     * disabled by a write of Enable refuses it. A log built with a Log_DeviceObjectProperty also samples that
     * property itself: see {@link LocalObject#trendLog}.
     *
     * <p>With a {@linkplain Builder#stateStore(StateStore) state store}, the newest records survive a restart. A record
     * given again before {@link #start()}, with the same time and value as a stored one, is not added twice.
     *
     * @param trendLog a Trend Log of this server
     * @param time     when the value was taken (year 1900..2154)
     * @param value    a {@link BACnetValue.Bool}, {@link BACnetValue.Real}, {@link BACnetValue.Enumerated},
     *                 {@link BACnetValue.Unsigned}, {@link BACnetValue.Signed}, {@link BACnetValue.BitString} or
     *                 {@link BACnetValue.Null}
     * @return {@code false} when a full log with Stop_When_Full refused the record
     * @throws IllegalArgumentException if the object is not a Trend Log of this server, or the value or time cannot
     *                                  be logged
     */
    boolean logRecord(ObjectIdentifier trendLog, Instant time, BACnetValue value);

    /**
     * As {@link #logRecord(ObjectIdentifier, Instant, BACnetValue)}, with the Status_Flags of the logged object
     * (in-alarm, fault, overridden, out-of-service), kept in the record as a polled log keeps them.
     *
     * @param trendLog     a Trend Log of this server
     * @param time         when the value was taken (year 1900 to 2154)
     * @param value        the value, of a type that {@link #logRecord(ObjectIdentifier, Instant, BACnetValue)} accepts
     * @param inAlarm      the in-alarm flag of the logged object
     * @param fault        the fault flag of the logged object
     * @param overridden   the overridden flag of the logged object
     * @param outOfService the out-of-service flag of the logged object
     * @return {@code false} when a full log with Stop_When_Full refused the record
     * @throws IllegalArgumentException if the object is not a Trend Log of this server, or the value or the time cannot
     *                                  be logged
     */
    boolean logRecord(ObjectIdentifier trendLog, Instant time, BACnetValue value, boolean inAlarm, boolean fault,
                      boolean overridden, boolean outOfService);

    /**
     * Adds a record to a Trend Log Multiple, with one value for each of its members. The rules of
     * {@link #logRecord(ObjectIdentifier, Instant, BACnetValue)} apply.
     *
     * @param trendLogMultiple a Trend Log Multiple of this server
     * @param time             when the values were taken (year 1900 to 2154)
     * @param values           one value for each member, in their order, each of a type that
     *                         {@link #logRecord(ObjectIdentifier, Instant, BACnetValue)} accepts
     * @return {@code false} when the log is disabled, or a full log with Stop_When_Full refused the record
     * @throws IllegalArgumentException if the object is not a Trend Log Multiple of this server, the number of values is
     *                                  not the number of members, or a value or the time cannot be logged
     */
    boolean logRecord(ObjectIdentifier trendLogMultiple, Instant time, List<BACnetValue> values);

    /**
     * The content of a File object (a copy).
     *
     * @param file a File object of this server
     * @return a copy of the content
     * @throws IllegalArgumentException if the object is not a File object of this server
     */
    byte[] fileContent(ObjectIdentifier file);

    /**
     * The value of a property the application added: with {@link LocalObject.Builder#property} and its variants, or
     * with {@link Builder#deviceProperty} for the Device object. A list or an array is a
     * {@link BACnetValue.ValueList}. Also the value of a property that
     * {@link #setProperty(ObjectIdentifier, PropertyIdentifier, BACnetValue) setProperty} changes in a Schedule or a
     * Calendar object, or in the Device object of a {@linkplain Builder#timeMaster time master}.
     *
     * @param object the object
     * @param property the property
     * @return the value
     * @throws IllegalArgumentException if the object is unknown, or {@code setProperty} does not apply to the property
     */
    BACnetValue property(ObjectIdentifier object, PropertyIdentifier property);

    /**
     * Changes the value of a property the application added. COV subscribers to it are notified. It needs no
     * {@link WritePolicy}: the policy is for writes from the network.
     *
     * <p>It also changes the configuration of three types of objects at run time. For the Device object of a
     * {@linkplain Builder#timeMaster time master}: Time_Synchronization_Recipients, UTC_Time_Synchronization_Recipients,
     * Time_Synchronization_Interval, Align_Intervals and Interval_Offset. For a
     * {@linkplain LocalObject#calendar Calendar object}: Date_List. For a
     * {@linkplain LocalObject#schedule Schedule object}: Weekly_Schedule, Exception_Schedule, Effective_Period,
     * Schedule_Default, List_Of_Object_Property_References, Priority_For_Writing and, when the object has it,
     * Write_Every_Scheduled_Action. The new configuration has its effect at once. Make the value with the datatypes of
     * {@code com.monindo.protocol.bacnet.type}, such as {@code Datatypes.listOf(CalendarEntry.TYPE).encode(entries)}.
     *
     * @param object the object
     * @param property the property
     * @param value    the new value
     * @throws IllegalArgumentException if the object is unknown, the application did not add the property to it and it
     *                                  is not one of the properties above, or the value has the wrong datatype or is
     *                                  not valid for the property
     * @throws IllegalStateException    for the Present_Value of a Schedule object that is in service
     */
    void setProperty(ObjectIdentifier object, PropertyIdentifier property, BACnetValue value);

    /**
     * Replaces the content of a File object (copied).
     *
     * @param file    a File object of this server
     * @param content the new content; the server copies it
     * @throws IllegalArgumentException if the object is not a File of this server or the content is longer than its
     *                                  maximum size
     */
    void setFileContent(ObjectIdentifier file, byte[] content);

    /**
     * Sets the Event_State of an object built with event reporting ({@link LocalObject.EventReporting}). A change
     * records the transition's time stamp (the local time of {@code time}) and, when the transition needs an
     * acknowledgement, clears it in Acked_Transitions; Status_Flags in-alarm follows (COV subscribers are notified).
     * The recipients of the object's {@linkplain LocalObject#notificationClass Notification Class} are notified. An
     * analog object built with {@link LocalObject.OutOfRange} sets its own Event_State from Present_Value; this call
     * still forces it (the algorithm resumes at the next evaluation).
     *
     * <p>While the {@linkplain #setReliability reliability} of the object is a fault, Event_State is {@code fault} and
     * the call changes nothing.
     *
     * <p>While Event_Detection_Enable of the object is FALSE (a peer can write it when the {@link WritePolicy} permits
     * it), the call changes nothing: Event_State stays normal.
     *
     * @param object the object
     * @param state  the new event state
     * @param time   when the transition occurred
     * @throws IllegalArgumentException if the object is unknown or has no event reporting
     */
    void setEventState(ObjectIdentifier object, EventState state, Instant time);

    /**
     * Issues an alert: tells the recipients of an {@linkplain LocalObject#alertEnrollment Alert Enrollment} about
     * something that is no alarm, such as "filter changed" or "calibration done". An alert has no state, and nobody
     * acknowledges it.
     *
     * {@snippet class=JavadocSnippetsTest region=issue-alert}
     *
     * <p>The notification has the event type extended. It holds the vendor identifier of this device,
     * {@code extendedEventType}, the identifier of {@code source}, then {@code parameters}. The recipients need the
     * documentation of your product to know what the number and the parameters mean.
     *
     * @param alertEnrollment   the Alert Enrollment object
     * @param source            the object that the alert is about; the Device object when it is about no other object.
     *                          It becomes the Present_Value of the Alert Enrollment
     * @param extendedEventType the number that your product gives to this kind of alert, 0 to 4294967295
     * @param parameters        more data about the alert, or an empty list
     * @return {@code false} if Event_Detection_Enable of the Alert Enrollment is FALSE: nothing is sent
     * @throws IllegalArgumentException if an object is unknown, {@code alertEnrollment} is not an Alert Enrollment, the
     *                                  number is out of range, or the parameters do not fit in one message (about 1400
     *                                  octets)
     */
    boolean issueAlert(ObjectIdentifier alertEnrollment, ObjectIdentifier source, long extendedEventType,
                       List<ExtendedNotificationParameter> parameters);

    /** How the server answers a Who-Is (both reach the requester). */
    enum IAmReply {
        /** A local broadcast I-Am (unicast through the router for a requester on a remote network). Default. */
        BROADCAST,
        /** A unicast I-Am to the requester. */
        UNICAST
    }

    /**
     * Builder of a {@link BACnetServer}. Required: {@link #device(int, String)}, {@link #vendor(int, String)} and a
     * bind address ({@link #bindAddress(InetAddress)} or {@link #bindAllInterfaces()}).
     */
    final class Builder {
        private int deviceInstance = -1;
        private String deviceName;
        private int vendorId = -1;
        private String vendorName;
        private String modelName = "bacnet-server";
        private String firmwareRevision = AnomalyReports.version(BACnetServer.class);
        private String applicationSoftwareVersion = AnomalyReports.version(BACnetServer.class);
        private String description;
        private String location;
        private String bindAddress; // IP literal: InetAddress is not final, SpotBugs EI_EXPOSE_REP2
        private boolean bindAll;
        private boolean bindWildcard;
        private int port = BACnetAddress.DEFAULT_PORT;
        private String broadcastAddress; // IP literal
        private String multicastGroup; // IP literal
        private int broadcastPort = -1;
        private Duration apduTimeout = Duration.ofSeconds(3);
        private int retries = 3;
        private Duration segmentTimeout;
        private WritePolicy writePolicy = WritePolicy.denyAll();
        private Consumer<RemoteWrite> writeListener;
        private WriteHandler writeHandler;
        private Predicate<InetSocketAddress> peerFilter;
        private IAmReply iAmReply = IAmReply.BROADCAST;
        private boolean announceOnStart = true;
        private ServerLimits limits = ServerLimits.defaults();
        private Executor callbackExecutor;
        private ScheduledExecutorService scheduler;
        private ThreadFactory threadFactory;
        private DiagnosticListener diagnosticListener;
        private DeviceControlPolicy deviceControlPolicy = DeviceControlPolicy.denyAll();
        private Password deviceControlPassword;
        private Consumer<RemoteDeviceControl.Reinitialize> reinitializeHandler;
        private Consumer<TimeSynchronization> timeSyncListener;
        private ObjectManagementPolicy objectManagementPolicy = ObjectManagementPolicy.denyAll();
        private ListElementPolicy listElementPolicy = ListElementPolicy.denyAll();
        private Function<RemoteRequest<PrivateTransfer>, Optional<PrivateTransfer>> privateTransferHandler;
        private Predicate<RemoteRequest<TextMessage>> textMessageHandler;
        private Predicate<RemoteRequest<LifeSafetyOperationRequest>> lifeSafetyHandler;
        private Consumer<RemoteRequest<WriteGroupRequest>> writeGroupListener;
        private boolean acceptNonStandardWriteGroup;
        private boolean reexecuteSegmentedReads;
        private boolean allowBroadcastRecipients;
        private boolean allowRemoteScheduleTargets;
        private boolean allowRemoteLogMembers;
        private Consumer<ScheduledWrite> scheduledWriteListener;
        private Clock clock = Clock.systemDefaultZone();
        private TimeMaster timeMaster;
        private boolean anomalyReports;
        private Consumer<RemoteRequest<YouAreRequest>> youAreListener;
        private Consumer<RemoteRequest<WhoAmIRequest>> whoAmIListener;
        private Predicate<RemoteRequest<AuditNotificationRequest>> auditNotificationHandler;
        private Function<RemoteRequest<AuditLogQueryRequest>, Optional<AuditLogQueryAck>> auditLogQueryHandler;
        private Function<RemoteRequest<AuthRequest>, Optional<AuthResponse>> authRequestHandler;
        private Consumer<RemoteObjectManagement> objectManagementListener;
        private FileWritePolicy fileWritePolicy = FileWritePolicy.denyAll();
        private Consumer<RemoteFileWrite> fileWriteListener;
        private AlarmAcknowledgementPolicy alarmAcknowledgementPolicy = AlarmAcknowledgementPolicy.denyAll();
        private Consumer<RemoteAlarmAcknowledgement> alarmAcknowledgementListener;
        private SecureConnect secureConnect;
        private ScHub hub;
        private ScDirectAccept directAccept;
        private ScNetworkPort networkPort;
        private StateStore stateStore;
        private DefaultBACnetNode node;
        private final List<LocalObject.Property> deviceProperties = new ArrayList<>();
        /** The options set that belong to a node: refused when the node is given. */
        private final Set<String> nodeOptions = new LinkedHashSet<>();

        private Builder() {
        }

        /**
         * Runs the server on {@code node}, shared with a client of the same application: one socket, one Device
         * identity. The node must have a Device identity. The socket, identity, timeout, executor, scheduler and
         * thread-factory options then come from the node and must not be set here. {@link #close()} leaves the node
         * open.
         *
         * <p>On a BACnet/SC node, {@link #networkPort(ScNetworkPort)} is required here, and {@link #hub(ScHub)} and
         * {@link #directConnect(ScDirectAccept)} are allowed. Build the server before anything starts the node. The hub
         * function and the direct listener open when the node starts and close with the server.
         *
         * @param node a node that {@link BACnetNode#builder()} made, with a Device identity
         * @return this builder
         * @throws IllegalArgumentException if the node was not made by {@link BACnetNode#builder()}
         */
        public Builder node(BACnetNode node) {
            if (!(Objects.requireNonNull(node, "node") instanceof DefaultBACnetNode n)) {
                throw new IllegalArgumentException("not a node built by BACnetNode.builder()");
            }
            this.node = n;
            return this;
        }

        /**
         * Device instance (0..4194302; 4194303 is the wildcard) and Object_Name. The name must be unique on the
         * BACnet internetwork.
         *
         * @param instance the instance of the Device object, 0 to 4194302
         * @param name     the Object_Name of the Device object, not empty
         * @return this builder
         * @throws IllegalArgumentException if the instance is out of range, or the name is empty or too long
         */
        public Builder device(int instance, String name) {
            nodeOptions.add("device");
            if (instance < 0 || instance >= ObjectIdentifier.WILDCARD_INSTANCE) {
                throw new IllegalArgumentException("device instance out of range 0..4194302: " + instance);
            }
            this.deviceInstance = instance;
            this.deviceName = text(name, "device name");
            if (name.isEmpty()) {
                throw new IllegalArgumentException("device name must not be empty");
            }
            return this;
        }

        /**
         * Vendor_Identifier (0..65535, assigned by ASHRAE) and Vendor_Name.
         *
         * @param id   the Vendor_Identifier, 0 to 65535
         * @param name the Vendor_Name
         * @return this builder
         * @throws IllegalArgumentException if the identifier is out of range, or the name is too long
         */
        public Builder vendor(int id, String name) {
            nodeOptions.add("vendor");
            if (id < 0 || id > 0xFFFF) {
                throw new IllegalArgumentException("vendor identifier out of range 0..65535: " + id);
            }
            this.vendorId = id;
            this.vendorName = text(name, "vendor name");
            return this;
        }

        /**
         * The Model_Name of the Device object; {@code bacnet-server} by default.
         *
         * @param name the name
         * @return this builder
         * @throws IllegalArgumentException if the name is too long
         */
        public Builder modelName(String name) {
            nodeOptions.add("modelName");
            this.modelName = text(name, "model name");
            return this;
        }

        /**
         * The Firmware_Revision of the Device object. By default, the version of this library.
         *
         * @param revision the revision
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder firmwareRevision(String revision) {
            nodeOptions.add("firmwareRevision");
            this.firmwareRevision = text(revision, "firmware revision");
            return this;
        }

        /**
         * The Application_Software_Version of the Device object. By default, the version of this library.
         *
         * @param version the version
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder applicationSoftwareVersion(String version) {
            nodeOptions.add("applicationSoftwareVersion");
            this.applicationSoftwareVersion = text(version, "application software version");
            return this;
        }

        /**
         * The Description of the Device object; none by default.
         *
         * @param description the description
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder description(String description) {
            nodeOptions.add("description");
            this.description = text(description, "description");
            return this;
        }

        /**
         * The Location of the Device object; none by default.
         *
         * @param location the location
         * @return this builder
         * @throws IllegalArgumentException if the text is too long
         */
        public Builder location(String location) {
            nodeOptions.add("location");
            this.location = text(location, "location");
            return this;
        }

        /**
         * Binds the socket to one local address. An IPv4 address makes a BACnet/IP server, whose broadcast address is
         * used
         * unless set explicitly. An IPv6 address of one interface makes a BACnet/IPv6 server, which joins its
         * {@link #multicastGroup(InetAddress)} on that interface.
         *
         * @param address the address of the interface on the BACnet network
         * @return this builder
         */
        public Builder bindAddress(InetAddress address) {
            nodeOptions.add("bindAddress");
            Objects.requireNonNull(address, "address");
            this.bindAddress = address.getHostAddress();
            this.bindWildcard = address.isAnyLocalAddress();
            this.bindAll = false;
            return this;
        }

        /**
         * Binds the socket to every interface (0.0.0.0). An explicit choice: it widens the attack surface.
         *
         * @return this builder
         */
        public Builder bindAllInterfaces() {
            nodeOptions.add("bindAllInterfaces");
            this.bindAddress = null;
            this.bindWildcard = false;
            this.bindAll = true;
            return this;
        }

        /**
         * UDP port, default 47808. 0 binds an ephemeral port (tests).
         *
         * @param port the port, 0 to 65535
         * @return this builder
         * @throws IllegalArgumentException if the port is out of range
         */
        public Builder port(int port) {
            nodeOptions.add("port");
            if (port < 0 || port > 0xFFFF) {
                throw new IllegalArgumentException("port out of range 0..65535: " + port);
            }
            this.port = port;
            return this;
        }

        /**
         * Destination of broadcast I-Ams. Default: the bound interface's directed broadcast.
         *
         * @param address an IPv4 address
         * @return this builder
         * @throws IllegalArgumentException if the address is not IPv4
         */
        public Builder broadcastAddress(InetAddress address) {
            nodeOptions.add("broadcastAddress");
            Objects.requireNonNull(address, "address");
            if (address.getAddress().length != 4) {
                throw new IllegalArgumentException("BACnet/IP (Annex J) needs an IPv4 address");
            }
            this.broadcastAddress = address.getHostAddress();
            return this;
        }

        /**
         * The multicast group of a BACnet/IPv6 network. Every node of the network uses the same one. Default:
         * {@code ff02::bac0}, the local link.
         *
         * @param group an IPv6 multicast address
         * @return this builder
         * @throws IllegalArgumentException if the group is not an IPv6 multicast address
         */
        public Builder multicastGroup(InetAddress group) {
            nodeOptions.add("multicastGroup");
            Objects.requireNonNull(group, "group");
            if (group.getAddress().length != 16 || !group.isMulticastAddress()) {
                throw new IllegalArgumentException("the group is an IPv6 multicast address: " + group);
            }
            this.multicastGroup = group.getHostAddress();
            return this;
        }

        /**
         * UDP port broadcasts are sent to. Default: the local port, or 47808 when the local port is ephemeral.
         *
         * @param port the port, 1 to 65535
         * @return this builder
         * @throws IllegalArgumentException if the port is out of range
         */
        public Builder broadcastPort(int port) {
            nodeOptions.add("broadcastPort");
            if (port < 1 || port > 0xFFFF) {
                throw new IllegalArgumentException("port out of range 1..65535: " + port);
            }
            this.broadcastPort = port;
            return this;
        }

        /**
         * APDU_Timeout: wait for a Segment-ACK or a notification's ACK before retrying, 100 ms..60 s; default 3 s.
         *
         * @param timeout the time, 100 ms to 60 s
         * @return this builder
         * @throws IllegalArgumentException if the time is out of range
         */
        public Builder apduTimeout(Duration timeout) {
            nodeOptions.add("apduTimeout");
            this.apduTimeout = duration(timeout, Duration.ofMillis(100), Duration.ofSeconds(60), "APDU timeout");
            return this;
        }

        /**
         * Number_Of_APDU_Retries, 0..10; default 3.
         *
         * @param retries the number, 0 to 10
         * @return this builder
         * @throws IllegalArgumentException if the number is out of range
         */
        public Builder retries(int retries) {
            nodeOptions.add("retries");
            if (retries < 0 || retries > 10) {
                throw new IllegalArgumentException("retries out of range 0..10: " + retries);
            }
            this.retries = retries;
            return this;
        }

        /**
         * APDU_Segment_Timeout; default the APDU timeout. The server waits this time for the Segment-ACK of a
         * segmented answer, then sends the window again. It waits four times this time for the next segment of a
         * segmented request.
         *
         * @param timeout the time, 100 ms to 60 s
         * @return this builder
         * @throws IllegalArgumentException if the time is out of range
         */
        public Builder segmentTimeout(Duration timeout) {
            nodeOptions.add("segmentTimeout");
            this.segmentTimeout = duration(timeout, Duration.ofMillis(100), Duration.ofSeconds(60), "segment timeout");
            return this;
        }

        /**
         * Adds a proprietary property (identifier 512 and above) to the Device object. Network writes to it are
         * refused; change it with {@link BACnetServer#setProperty}. At most
         * {@value LocalObject#MAX_ADDED_PROPERTIES}.
         *
         * @param property the property, 512 or more
         * @param value    its first value
         * @return this builder
         * @throws IllegalArgumentException if the identifier is less than 512, or the property is already added
         * @throws IllegalStateException    if the Device object already has the most added properties
         */
        public Builder deviceProperty(PropertyIdentifier property, BACnetValue value) {
            if (property.value() < LocalObject.FIRST_PROPRIETARY_PROPERTY) {
                throw new IllegalArgumentException("a property added to the Device object has an identifier of "
                        + LocalObject.FIRST_PROPRIETARY_PROPERTY + " or above");
            }
            if (deviceProperties.size() >= LocalObject.MAX_ADDED_PROPERTIES) {
                throw new IllegalStateException("at most " + LocalObject.MAX_ADDED_PROPERTIES + " added properties");
            }
            if (deviceProperties.stream().anyMatch(p -> p.identifier().equals(property))) {
                throw new IllegalArgumentException("property " + property.value() + " added twice");
            }
            deviceProperties.add(new LocalObject.Property(property, value, false, false));
            return this;
        }

        /**
         * Decides which writes from the network are executed. Default {@link WritePolicy#denyAll()}.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder writePolicy(WritePolicy policy) {
            this.writePolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Carries out each permitted write before the server applies and answers it: the server waits for the
         * handler, up to {@link ServerLimits#maxWriteHandlerTime()}, and answers with an Error when the handler
         * refuses or fails. Default: none, each permitted write is applied and answered at once. The handler does
         * not replace the {@link #writePolicy(WritePolicy)}: the server asks it only for the writes that the policy
         * permits. See {@link WriteHandler}.
         *
         * @param handler the handler
         * @return this builder
         */
        public Builder writeHandler(WriteHandler handler) {
            this.writeHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Decides which DeviceCommunicationControl and ReinitializeDevice requests are executed. Default
         * {@link DeviceControlPolicy#denyAll()}: both are refused with services/service-request-denied.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder deviceControlPolicy(DeviceControlPolicy policy) {
            this.deviceControlPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * The password a DeviceCommunicationControl or ReinitializeDevice must carry (1..20 characters), checked after
         * the {@link DeviceControlPolicy}: a missing or wrong password gives security/password-failure.
         * Default: none, and a password in the request is then ignored. The array is copied; clear yours after the
         * call. The server keeps its copy as characters, never logs it, and overwrites it on {@link #close()}. The
         * password travels in clear text on BACnet/IP: it is a guard against mistakes, not a security control.
         *
         * @param password the password, 1 to 20 characters
         * @return this builder
         * @throws IllegalArgumentException if it is empty or longer than 20 characters
         */
        public Builder deviceControlPassword(char[] password) {
            Objects.requireNonNull(password, "password");
            this.deviceControlPassword = Password.copyOf(password);
            return this;
        }

        /**
         * Receives each accepted coldstart, warmstart or activate-changes ReinitializeDevice, on the callback executor,
         * after the SimpleACK was sent. What to restart is the application's decision; the server does
         * nothing else. Default: none, and every ReinitializeDevice is refused with services/service-request-denied.
         *
         * @param handler the handler
         * @return this builder
         */
        public Builder reinitializeHandler(Consumer<RemoteDeviceControl.Reinitialize> handler) {
            this.reinitializeHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Receives each TimeSynchronization and UTCTimeSynchronization, on the callback executor. The server never sets
         * a clock. Default: none (they are counted and discarded, and not listed in Protocol_Services_Supported).
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder timeSyncListener(Consumer<TimeSynchronization> listener) {
            this.timeSyncListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Decides which CreateObject and DeleteObject requests are executed. Default
         * {@link ObjectManagementPolicy#denyAll()}: both are refused with services/service-request-denied.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder objectManagementPolicy(ObjectManagementPolicy policy) {
            this.objectManagementPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Who may add and remove list elements. Default: {@link ListElementPolicy#denyAll()}.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder listElementPolicy(ListElementPolicy policy) {
            this.listElementPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Executes a vendor's own service (PrivateTransfer). The result answers the confirmed form; an empty result
         * refuses it. Without a handler the server does not execute the service.
         *
         * @param handler the handler: the answer, or empty to refuse
         * @return this builder
         */
        public Builder privateTransferHandler(
                Function<RemoteRequest<PrivateTransfer>, Optional<PrivateTransfer>> handler) {
            this.privateTransferHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Takes text messages; {@code false} refuses a confirmed one.
         *
         * @param handler the handler: {@code true} to accept
         * @return this builder
         */
        public Builder textMessageHandler(Predicate<RemoteRequest<TextMessage>> handler) {
            this.textMessageHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Executes LifeSafetyOperation; {@code false} refuses it. The server changes nothing by itself.
         *
         * @param handler the handler: {@code true} to accept
         * @return this builder
         */
        public Builder lifeSafetyHandler(Predicate<RemoteRequest<LifeSafetyOperationRequest>> handler) {
            this.lifeSafetyHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Receives WriteGroup requests. The server writes nothing by itself.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder writeGroupListener(Consumer<RemoteRequest<WriteGroupRequest>> listener) {
            this.writeGroupListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Whether {@link #writeGroupListener} also gets WriteGroup requests in the other
         * {@link com.monindo.protocol.bacnet.type.WriteGroupLayout layouts}, as some stacks send them. Default
         * {@code false}: such a request is dropped, and a diagnostic event names its layout.
         *
         * @param accept {@code true} to give these requests to the listener
         * @return this builder
         */
        public Builder acceptNonStandardWriteGroup(boolean accept) {
            this.acceptNonStandardWriteGroup = accept;
            return this;
        }

        /**
         * Receives the You-Are requests that name this vendor and model. The server does not change its identity: the
         * application checks the serial number and decides.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder youAreListener(Consumer<RemoteRequest<YouAreRequest>> listener) {
            this.youAreListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Receives the Who-Am-I requests of devices that ask for an identity. The server answers nothing by itself:
         * the application checks the sender and the serial number, which anyone on the network can forge, and calls
         * {@link BACnetServer#broadcastYouAre} if it assigns one.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder whoAmIListener(Consumer<RemoteRequest<WhoAmIRequest>> listener) {
            this.whoAmIListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Takes audit notifications; {@code false} refuses a confirmed one.
         *
         * @param handler the handler: {@code true} to accept
         * @return this builder
         */
        public Builder auditNotificationHandler(Predicate<RemoteRequest<AuditNotificationRequest>> handler) {
            this.auditNotificationHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Answers AuditLogQuery from the application's audit log; an empty result refuses the query.
         *
         * @param handler the handler: the answer, or empty to refuse
         * @return this builder
         */
        public Builder auditLogQueryHandler(
                Function<RemoteRequest<AuditLogQueryRequest>, Optional<AuditLogQueryAck>> handler) {
            this.auditLogQueryHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Answers AuthRequest; an empty result refuses it. The library issues no token by itself.
         *
         * @param handler the handler: the answer, or empty to refuse
         * @return this builder
         */
        public Builder authRequestHandler(Function<RemoteRequest<AuthRequest>, Optional<AuthResponse>> handler) {
            this.authRequestHandler = Objects.requireNonNull(handler, "handler");
            return this;
        }

        /**
         * Receives every executed CreateObject (with the object created) and DeleteObject, on the callback executor.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder objectManagementListener(Consumer<RemoteObjectManagement> listener) {
            this.objectManagementListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Decides which AtomicWriteFile requests are executed. Default {@link FileWritePolicy#denyAll()}: every one is
         * refused with services/file-access-denied.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder fileWritePolicy(FileWritePolicy policy) {
            this.fileWritePolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Receives every committed AtomicWriteFile, on the callback executor, and every write of File_Size: this one has
         * no data, and its start position is the new size.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder fileWriteListener(Consumer<RemoteFileWrite> listener) {
            this.fileWriteListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Whether the Recipient_List of a Notification Class object can hold a broadcast address. Default
         * {@code false}: such a recipient is refused, from the network and from the application. For the recipients of the
         * {@linkplain #timeMaster time master}, it applies to the network only.
         *
         * <p>Security effect: with {@code true}, a peer that can write a recipient list makes the server send each
         * alarm, or the time, to every device of a network. A multicast address and the address of the server itself are always
         * refused.
         *
         * @param allow {@code true} to accept broadcast recipients
         * @return this builder
         */
        public Builder allowBroadcastRecipients(boolean allow) {
            this.allowBroadcastRecipients = allow;
            return this;
        }

        /**
         * Whether a {@linkplain LocalObject#schedule Schedule object} can write properties of other devices. Default
         * {@code false}: such a member is refused, from the network and from the application.
         *
         * <p>Security effect: with {@code true}, a peer that can write the List_Of_Object_Property_References of a
         * schedule makes this server write to other devices, with the address and the permissions of this server. The
         * server finds a device with Who-Is and I-Am, which nobody authenticates.
         *
         * <p>Each write carries the {@linkplain LocalObject.Builder#priorityForWriting priority of the schedule}. Most
         * devices ignore it for a property that is not commandable. Some devices refuse the write with
         * {@code property}/{@code write-access-denied}; Reliability is then {@code configuration-error}.
         *
         * @param allow {@code true} to accept members on other devices
         * @return this builder
         */
        public Builder allowRemoteScheduleTargets(boolean allow) {
            this.allowRemoteScheduleTargets = allow;
            return this;
        }

        /**
         * Whether a {@linkplain LocalObject#trendLog Trend Log} or a {@linkplain LocalObject#trendLogMultiple Trend Log
         * Multiple} can log properties of other devices. Default {@code false}: such a member is refused, from the network
         * and from the application.
         *
         * <p>Security effect: with {@code true}, a peer that can write the members of a Trend Log Multiple makes this
         * server read other devices, with the address and the permissions of this server, and reads the values in the log.
         * The server finds a device with Who-Is and I-Am, which nobody authenticates, so a logged value of another device
         * proves nothing.
         *
         * @param allow {@code true} to accept members on other devices
         * @return this builder
         */
        public Builder allowRemoteLogMembers(boolean allow) {
            this.allowRemoteLogMembers = allow;
            return this;
        }

        /**
         * Receives each write of a {@linkplain LocalObject#schedule Schedule object}, on the callback executor: to
         * drive the process, or to keep a record. It also receives each new failure; the same failure of the same
         * member comes again only after a success. The {@linkplain #writeListener write listener} and the
         * {@linkplain #writeHandler write handler} get only what the network writes.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder scheduledWriteListener(Consumer<ScheduledWrite> listener) {
            this.scheduledWriteListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * The clock and the time zone of the device. Default {@link Clock#systemDefaultZone()}. The schedules, the
         * calendars, the logs and the time stamps of events follow it, and Local_Date, Local_Time, UTC_Offset and
         * Daylight_Savings_Status of the Device object give its time.
         *
         * <p>The server reads the clock at least once each second, so a jump of the clock, or a change to or from
         * daylight saving time, has an effect within one second. The server never sets a clock. An application that
         * follows the {@linkplain #timeSyncListener time synchronizations} of the network, and cannot set the clock of
         * the computer, gives a clock of its own here. The clock must be thread-safe and must not block.
         *
         * @param clock the clock
         * @return this builder
         */
        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        /**
         * Makes the server a time master: it sends the time of its {@linkplain #clock clock} to other devices, and its
         * Device object has the properties of the function. Default: the server sends no time and has no such property.
         *
         * <p>Security effect: see {@linkplain TimeMaster##network what the network can change}.
         *
         * @param settings the recipients and the interval. {@link #build()} checks the recipients: at most
         *                 {@link ServerLimits#maxRecipientsPerClass()} in a list, no multicast address, and not the server
         *                 itself
         * @return this builder
         */
        public Builder timeMaster(TimeMaster settings) {
            this.timeMaster = Objects.requireNonNull(settings, "settings");
            return this;
        }

        /**
         * Decides which AcknowledgeAlarm requests are applied. Default {@link AlarmAcknowledgementPolicy#denyAll()}:
         * every one is refused with services/service-request-denied.
         *
         * @param policy the policy
         * @return this builder
         */
        public Builder alarmAcknowledgementPolicy(AlarmAcknowledgementPolicy policy) {
            this.alarmAcknowledgementPolicy = Objects.requireNonNull(policy, "policy");
            return this;
        }

        /**
         * Receives every applied AcknowledgeAlarm, on the callback executor.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder alarmAcknowledgementListener(Consumer<RemoteAlarmAcknowledgement> listener) {
            this.alarmAcknowledgementListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Receives every committed write from the network, on the callback executor.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder writeListener(Consumer<RemoteWrite> listener) {
            this.writeListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Makes the server a BACnet/SC node (Annex AB): it connects to the hub in {@code settings} over TLS 1.3 and
         * serves requests received through it. Replaces the BACnet/IP options ({@link #bindAddress(InetAddress)},
         * {@link #bindAllInterfaces()}). {@link BACnetServer#start()} fails closed when the credentials are missing,
         * malformed or expired, or when no hub can be reached.
         *
         * @param settings the hub, the credentials and the timers
         * @return this builder
         */
        public Builder secureConnect(SecureConnect settings) {
            nodeOptions.add("secureConnect");
            this.secureConnect = Objects.requireNonNull(settings, "settings");
            return this;
        }

        /**
         * Adds the BACnet/SC hub function (Annex AB.5): the server also accepts hub connections from other nodes and
         * forwards between them. Needs {@link #secureConnect(SecureConnect)}: the server's own node connects to a hub,
         * usually its own ({@code wss://127.0.0.1:<port>}). The hub itself does not accept direct connections: it
         * answers an Address-Resolution addressed to it with NAK OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED; see
         * {@link #directConnect(ScDirectAccept)} for the node.
         *
         * @param settings the settings of the hub function
         * @return this builder
         */
        public Builder hub(ScHub settings) {
            this.hub = Objects.requireNonNull(settings, "settings");
            return this;
        }

        /**
         * Lets other nodes open direct connections to this server (Annex AB.4): adds a TLS listener with the node's
         * credentials, advertises "direct connections accepted" and answers Address-Resolution with the URIs in
         * {@code settings}. Needs {@link #secureConnect(SecureConnect)}; independent of {@link #hub(ScHub)}.
         * {@link BACnetServer#start()} fails closed when the listener cannot be opened.
         *
         * @param settings the settings of the direct connections
         * @return this builder
         */
        public Builder directConnect(ScDirectAccept settings) {
            this.directAccept = Objects.requireNonNull(settings, "settings");
            return this;
        }

        /**
         * The Network Port object of the BACnet/SC node (135-2020cc, 12.56): its identity and the block of four
         * certificate File objects. <b>Required</b> with {@link #secureConnect(SecureConnect)}, refused without it:
         * a device with an SC port serves the port and its Device_UUID, read-only unless the port has a store and the
         * {@link WritePolicy} permits writes (the default refuses every write).
         *
         * @param port the Network Port object
         * @return this builder
         */
        public Builder networkPort(ScNetworkPort port) {
            this.networkPort = Objects.requireNonNull(port, "port");
            return this;
        }

        /**
         * Datagrams whose UDP source does not pass the filter are dropped before they are decoded; on BACnet/SC the
         * filter applies to the TCP peer of every hub connection, before the TLS handshake. A routed request (with a
         * source network) must also pass with its original requester: a BACnet/IP sender on the network of the
         * device's own gateway. Other routed requests are dropped. Default: none (every peer is served). The source
         * is not authenticated; see {@link WritePolicy}. The filter runs on the receive thread: it must be
         * thread-safe and must not block. It does not apply to a data link.
         *
         * @param filter {@code true} for a peer to serve
         * @return this builder
         */
        public Builder peerFilter(Predicate<InetSocketAddress> filter) {
            this.peerFilter = Objects.requireNonNull(filter, "filter");
            return this;
        }

        /**
         * How the server answers a Who-Is; {@link IAmReply#BROADCAST} by default.
         *
         * @param reply the kind of answer
         * @return this builder
         */
        public Builder iAmReply(IAmReply reply) {
            this.iAmReply = Objects.requireNonNull(reply, "reply");
            return this;
        }

        /**
         * Broadcast an I-Am when the server starts; default {@code true}.
         *
         * @param announce {@code true} to broadcast an I-Am
         * @return this builder
         */
        public Builder announceOnStart(boolean announce) {
            this.announceOnStart = announce;
            return this;
        }

        /**
         * Keeps what was changed after configuration across restarts. A request from the network that changes stored
         * data is then acknowledged only after the store committed it. Local API calls never wait for the store: their
         * changes are written shortly after. Default: none, nothing survives a restart. See {@link StateStore}.
         *
         * @param store the store
         * @return this builder
         */
        public Builder stateStore(StateStore store) {
            this.stateStore = Objects.requireNonNull(store, "store");
            return this;
        }

        /**
         * Whether a repeated read is executed again when its segmented answer is no longer held. A repeated request
         * has the same peer address and port, invoke id, service and parameters as an earlier one, inside the
         * duplicate window (APDU timeout &times; (retries + 1)). Default {@code false}: the server answers it with an
         * Abort. Set it to {@code true} for clients that reuse an invoke id soon after a long read.
         *
         * <p>This applies only to ReadProperty, ReadPropertyMultiple, ReadRange, AtomicReadFile,
         * GetEventInformation, GetAlarmSummary and GetEnrollmentSummary. No other request is executed twice. The
         * repeated read counts against the same rate and segmentation limits as a new request. It also lets a forged
         * source address cause a new segmented answer each time.
         *
         * @param reexecute {@code true} to execute such a read again
         * @return this builder
         */
        public Builder reexecuteSegmentedReads(boolean reexecute) {
            this.reexecuteSegmentedReads = reexecute;
            return this;
        }

        /**
         * The limits of the server: requests, subscriptions, objects and rates. {@link ServerLimits#defaults()} by
         * default.
         *
         * @param limits the limits
         * @return this builder
         */
        public Builder limits(ServerLimits limits) {
            this.limits = Objects.requireNonNull(limits, "limits");
            return this;
        }

        /**
         * Executor for write notifications and diagnostic events (never shut down by the server).
         *
         * @param executor the executor
         * @return this builder
         */
        public Builder callbackExecutor(Executor executor) {
            nodeOptions.add("callbackExecutor");
            this.callbackExecutor = Objects.requireNonNull(executor, "executor");
            return this;
        }

        /**
         * Scheduler for segment, notification and lifetime timers (never shut down by the server).
         *
         * @param scheduler the scheduler
         * @return this builder
         */
        public Builder scheduler(ScheduledExecutorService scheduler) {
            nodeOptions.add("scheduler");
            this.scheduler = Objects.requireNonNull(scheduler, "scheduler");
            return this;
        }

        /**
         * Factory of the receive thread, the request workers and the library-owned threads.
         *
         * @param factory the factory
         * @return this builder
         */
        public Builder threadFactory(ThreadFactory factory) {
            nodeOptions.add("threadFactory");
            this.threadFactory = Objects.requireNonNull(factory, "factory");
            return this;
        }

        /**
         * Receiver of diagnostic events. Default: {@link System.Logger} {@code com.monindo.protocol.bacnet}.
         *
         * @param listener the listener
         * @return this builder
         */
        public Builder diagnosticListener(DiagnosticListener listener) {
            this.diagnosticListener = Objects.requireNonNull(listener, "listener");
            return this;
        }

        /**
         * Whether to log a report of each protocol anomaly: a frame that the server drops as malformed, or an answer
         * that does not belong to its exchange. Each report is one line on the {@link System.Logger}
         * {@code com.monindo.protocol.bacnet.anomaly}, at level WARNING: a sentence that asks you to open an issue,
         * then the report as JSON. The report holds the frame without its passwords, keys and texts, and with other
         * addresses in place of the real ones. The server sends nothing anywhere. A report is logged once for the same
         * anomaly of the same vendor, then at most once an hour; at most ten reports are logged in a minute. With
         * {@link #node(BACnetNode)}, set it on the node instead. Default: {@code false}.
         *
         * @param enabled {@code true} to log the reports
         * @return this builder
         */
        public Builder anomalyReports(boolean enabled) {
            nodeOptions.add("anomalyReports");
            this.anomalyReports = enabled;
            return this;
        }

        /**
         * Builds the server (not started).
         *
         * @return the server
         * @throws IllegalStateException if the device, the vendor or the bind address was not chosen, or if two options
         *                               do not apply together, for example BACnet/IPv6 with the address {@code ::}
         * @throws IllegalArgumentException if the server refuses a recipient of the {@linkplain #timeMaster time master}
         */
        public BACnetServer build() {
            SecureConnect secure = secureConnect;
            if (node != null) {
                takeFromNode();
                if (peerFilter != null && node.usesDataLink()) {
                    // fail closed: the filter takes IP endpoints and would never be asked
                    throw new IllegalStateException("peerFilter(..) does not apply to a data link");
                }
                secure = node.settings().secureConnect();
            } else {
                if (deviceInstance < 0) {
                    throw new IllegalStateException("choose device(..)");
                }
                if (vendorId < 0) {
                    throw new IllegalStateException("choose vendor(..)");
                }
                if (secureConnect != null && (bindAddress != null || bindAll)) {
                    throw new IllegalStateException("secureConnect(..) replaces bindAddress(..)/bindAllInterfaces()");
                }
                if (secureConnect == null && bindAddress == null && !bindAll) {
                    throw new IllegalStateException("choose bindAddress(..), bindAllInterfaces() or secureConnect(..)");
                }
            }
            if (secure != null) {
                if (networkPort == null) {
                    throw new IllegalStateException("BACnet/SC needs networkPort(..): a BACnet/SC device serves its "
                            + "Network Port");
                }
            } else if (networkPort != null) {
                throw new IllegalStateException("networkPort(..) needs BACnet/SC: secureConnect(..)");
            } else if (hub != null) {
                throw new IllegalStateException("hub(..) needs BACnet/SC: secureConnect(..)");
            } else if (directAccept != null) {
                throw new IllegalStateException("directConnect(..) needs BACnet/SC: secureConnect(..)");
            }
            boolean ipv6 = bindAddress != null && bindAddress.indexOf(':') >= 0;
            if (node == null) {
                if (ipv6 && (bindWildcard || broadcastAddress != null || broadcastPort > 0)) {
                    throw new IllegalStateException(
                            "BACnet/IPv6 needs one bindAddress(..), and has a multicastGroup(..), not a broadcast one");
                }
                if (!ipv6 && multicastGroup != null) {
                    throw new IllegalStateException("multicastGroup(..) needs an IPv6 bindAddress(..)");
                }
            }
            DeviceIdentity identity = new DeviceIdentity(deviceInstance, deviceName, vendorId, vendorName, modelName,
                    firmwareRevision, applicationSoftwareVersion, description, location);
            NodeSettings.Network network = new NodeSettings.Network(bindAddress, port, broadcastAddress,
                    broadcastPort > 0 ? broadcastPort : (port == 0 ? BACnetAddress.DEFAULT_PORT : port), multicastGroup);
            NodeSettings.Timers timers = new NodeSettings.Timers(apduTimeout, retries,
                    segmentTimeout != null ? segmentTimeout : apduTimeout);
            NodeSettings.Execution execution = new NodeSettings.Execution(callbackExecutor, scheduler, threadFactory,
                    diagnosticListener, anomalyReports);
            ServerConfig.Access access = new ServerConfig.Access(writePolicy, writeHandler, writeListener,
                    deviceControlPolicy, reinitializeHandler, timeSyncListener, objectManagementPolicy,
                    objectManagementListener, fileWritePolicy, fileWriteListener, alarmAcknowledgementPolicy,
                    alarmAcknowledgementListener, scheduledWriteListener);
            ServiceHandlers handlers = new ServiceHandlers(listElementPolicy, privateTransferHandler,
                    textMessageHandler, lifeSafetyHandler, writeGroupListener, acceptNonStandardWriteGroup,
                    youAreListener, whoAmIListener, auditNotificationHandler, auditLogQueryHandler,
                    authRequestHandler);
            ServerConfig config = new ServerConfig(identity, network, timers, execution, access,
                    new ServerConfig.BacnetSc(secure, hub, directAccept, networkPort), peerFilter, iAmReply,
                    announceOnStart, limits, node, List.copyOf(deviceProperties), handlers,
                    Optional.ofNullable(stateStore), reexecuteSegmentedReads, allowBroadcastRecipients,
                    allowRemoteScheduleTargets, allowRemoteLogMembers, clock, Optional.ofNullable(timeMaster));
            return new DefaultBACnetServer(config, deviceControlPassword);
        }

        /** The identity and timers of the shared node; refuses what the node provides. */
        private void takeFromNode() {
            if (!nodeOptions.isEmpty()) {
                throw new IllegalStateException("node(..) provides or excludes " + String.join(", ", nodeOptions));
            }
            NodeSettings s = node.settings();
            if (s.identity() == null) {
                throw new IllegalStateException("a server needs a node with device(..)");
            }
            DeviceIdentity id = s.identity();
            deviceInstance = id.instance();
            deviceName = id.name();
            vendorId = id.vendorId();
            vendorName = id.vendorName();
            modelName = id.modelName();
            firmwareRevision = id.firmwareRevision();
            applicationSoftwareVersion = id.applicationSoftwareVersion();
            description = id.description();
            location = id.location();
            apduTimeout = s.timers().apduTimeout();
            retries = s.timers().retries();
            segmentTimeout = s.timers().segmentTimeout();
        }

        private static String text(String s, String what) {
            Objects.requireNonNull(s, what);
            if (s.length() > LocalObject.MAX_TEXT) {
                throw new IllegalArgumentException(what + " longer than " + LocalObject.MAX_TEXT + " characters");
            }
            return s;
        }

        private static Duration duration(Duration d, Duration min, Duration max, String what) {
            Objects.requireNonNull(d, what);
            if (d.compareTo(min) < 0 || d.compareTo(max) > 0) {
                throw new IllegalArgumentException(what + " must be between " + min + " and " + max);
            }
            return d;
        }
    }
}
