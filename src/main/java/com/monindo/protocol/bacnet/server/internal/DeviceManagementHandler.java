package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.DeviceControlPolicy;
import com.monindo.protocol.bacnet.apdu.DeviceManagementCodec;
import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetError;
import com.monindo.protocol.bacnet.CommunicationState;
import com.monindo.protocol.bacnet.ReinitializedState;
import com.monindo.protocol.bacnet.ErrorClass;
import com.monindo.protocol.bacnet.ErrorCode;
import com.monindo.protocol.bacnet.server.RemoteDeviceControl;
import com.monindo.protocol.bacnet.server.TimeSynchronization;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.apdu.Password;
import com.monindo.protocol.bacnet.apdu.ServiceChoice;
import com.monindo.protocol.bacnet.codec.DecodeException;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;

/**
 * DeviceCommunicationControl and ReinitializeDevice (request workers): policy, then password, then action; the
 * communication state they set; time synchronisation (receive thread).
 */
final class DeviceManagementHandler extends ServiceHandler {

    private final DefaultBACnetNode node;
    private final ScheduledExecutorService scheduler;
    private final BooleanSupplier open;
    /** Configured device-control password, or {@code null}; overwritten on close. */
    private final Password deviceControlPassword;
    /** Guards {@link #communicationTimer} and {@link #communicationGeneration}; never held while sending. */
    private final Object communicationLock = new Object();
    private volatile CommunicationState communication = CommunicationState.ENABLED;
    private ScheduledFuture<?> communicationTimer;
    private long communicationGeneration;

    /** {@code open}: whether the server is not closed. {@code password} is copied. */
    DeviceManagementHandler(ServerContext context, DefaultBACnetNode node, BooleanSupplier open, Password password) {
        super(context);
        this.node = node;
        this.scheduler = node.scheduler();
        this.open = open;
        this.deviceControlPassword = password == null ? null : password.copy();
    }

    CommunicationState communication() {
        return communication;
    }

    /** For tests: {@code true} when no password is configured or the configured one was overwritten. */
    boolean passwordCleared() {
        return deviceControlPassword == null || deviceControlPassword.isCleared();
    }

    /** Stops the timer and overwrites the password. */
    void close() {
        synchronized (communicationLock) {
            cancelCommunicationTimer();
        }
        if (deviceControlPassword != null) {
            deviceControlPassword.clear();
        }
    }

    private static final BACnetError PASSWORD_FAILURE = new BACnetError(ErrorClass.SECURITY,
            ErrorCode.PASSWORD_FAILURE);

    private static final BACnetError OPTIONAL_NOT_SUPPORTED = new BACnetError(ErrorClass.SERVICES,
            ErrorCode.OPTIONAL_FUNCTIONALITY_NOT_SUPPORTED);

    /** DeviceCommunicationControl. */
    Answer communicationControl(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int invokeId = c.invokeId();
        DeviceManagementCodec.DeviceCommunicationControl req = DeviceManagementCodec.decodeDeviceCommunicationControl(
                c.parameters(), decodeLimits);
        try {
            return deviceCommunicationControl(source, invokeId, req);
        } finally {
            req.clearPassword();
        }
    }

    /** ReinitializeDevice. */
    Answer reinitialize(BACnetAddress source, Apdu.ConfirmedRequest c) throws DecodeException {
        int invokeId = c.invokeId();
        DeviceManagementCodec.ReinitializeDevice req = DeviceManagementCodec.decodeReinitializeDevice(c.parameters(),
                decodeLimits);
        try {
            return reinitializeDevice(source, invokeId, req);
        } finally {
            req.clearPassword();
        }
    }

    /**
     * policy, then password, then SimpleACK. A disabling state applies after the ACK was sent (the
     * ACK must still leave); ENABLE applies before it, so a request sent as soon as the ACK arrives is answered.
     */
    private Answer deviceCommunicationControl(BACnetAddress source, int invokeId,
                                              DeviceManagementCodec.DeviceCommunicationControl req) {
        int service = ServiceChoice.DEVICE_COMMUNICATION_CONTROL;
        CommunicationState target = CommunicationState.of(req.enableDisable());
        Duration duration = req.minutes() < 0 || target == CommunicationState.ENABLED ? null
                : Duration.ofMinutes(req.minutes());
        RemoteDeviceControl.CommunicationControl request = new RemoteDeviceControl.CommunicationControl(
                Instant.now(), source, target, duration, requester(source));
        String what = "device-communication-control " + target.name().toLowerCase(java.util.Locale.ROOT)
                + (duration != null ? " for " + req.minutes() + " min" : "");
        BACnetError refused = authorize(source, request, req.hasPassword(), req.passwordMatches(deviceControlPassword),
                what);
        if (refused != null) {
            return error(invokeId, service, refused);
        }
        stats.deviceControlAccepted.increment();
        diagnostics.emit(Kind.DEVICE_CONTROL_ACCEPTED, source, what);
        if (target == CommunicationState.ENABLED) {
            setCommunication(target, null, source, "by " + what);
            return new Answer(new Apdu.SimpleAck(invokeId, service), null, null);
        }
        return new Answer(new Apdu.SimpleAck(invokeId, service), null,
                () -> setCommunication(target, duration, source, "by " + what));
    }

    /** policy, password, supported state, then SimpleACK and the handler after it. */
    private Answer reinitializeDevice(BACnetAddress source, int invokeId, DeviceManagementCodec.ReinitializeDevice req) {
        int service = ServiceChoice.REINITIALIZE_DEVICE;
        ReinitializedState state = ReinitializedState.of(req.state());
        RemoteDeviceControl.Reinitialize request = new RemoteDeviceControl.Reinitialize(Instant.now(), source, state,
                requester(source));
        String what = "reinitialize-device " + state.name().toLowerCase(java.util.Locale.ROOT);
        BACnetError refused = authorize(source, request, req.hasPassword(), req.passwordMatches(deviceControlPassword),
                what);
        if (refused == null && !handedToApplication(state)) {
            refused = OPTIONAL_NOT_SUPPORTED;
            deny(source, what + ": state not supported");
        }
        Consumer<RemoteDeviceControl.Reinitialize> handler = config.access().reinitializeHandler();
        if (refused == null && handler == null) {
            refused = SERVICE_REQUEST_DENIED;
            deny(source, what + ": no reinitialize handler");
        }
        if (refused != null) {
            return error(invokeId, service, refused);
        }
        stats.deviceControlAccepted.increment();
        diagnostics.emit(Kind.DEVICE_CONTROL_ACCEPTED, source, what);
        com.monindo.protocol.bacnet.server.ScPortChanges changes =
                state == ReinitializedState.COLDSTART ? null : database.networkPort().activatePending(state);
        com.monindo.protocol.bacnet.server.ScPortStore store = database.networkPort().portStore();
        return new Answer(new Apdu.SimpleAck(invokeId, service), null, () -> callback(() -> {
            if (changes != null && store != null) {
                try {
                    store.activate(changes); // persisted before the application restarts the server
                } catch (IOException | RuntimeException e) {
                    stats.listenerFailures.increment();
                    diagnostics.emit(Kind.STATE_CHANGED, null, "Network Port changes could not be stored");
                }
            }
            if (persistence != null) {
                persistence.drain(); // the application may restart: write what is pending first
            }
            handler.accept(request);
        }));
    }

    /** The states the server hands to the application; backup and restore are not supported. */
    private static boolean handedToApplication(ReinitializedState state) {
        return state == ReinitializedState.COLDSTART || state == ReinitializedState.WARMSTART
                || state == ReinitializedState.ACTIVATE_CHANGES;
    }

    /**
     * The policy (an exception is a refusal), then the password when one is configured. {@code null} when both pass.
     * The policy goes first so that a refused peer does not learn whether its password was right.
     */
    private BACnetError authorize(BACnetAddress source, RemoteDeviceControl request, boolean hasPassword,
                                  boolean passwordMatches, String what) {
        DeviceControlPolicy policy = config.access().deviceControlPolicy();
        String refused = refusal(policy::permits, request, "device-control policy",
                policy == DeviceControlPolicy.denyAll(), source, request.requester() != null);
        if (refused != null) {
            deny(source, what + ": " + refused);
            return SERVICE_REQUEST_DENIED;
        }
        if (deviceControlPassword != null && !(hasPassword && passwordMatches)) {
            deny(source, what + (hasPassword ? ": wrong password" : ": password missing"));
            return PASSWORD_FAILURE;
        }
        return null;
    }

    private void deny(BACnetAddress source, String what) {
        stats.deviceControlDenied.increment();
        diagnostics.emit(Kind.DEVICE_CONTROL_DENIED, source, what);
    }

    /**
     * Applies a communication state. A disabled state with a duration returns to {@link CommunicationState#ENABLED}
     * when it expires (on the scheduler); a new state cancels the previous timer.
     */
    void setCommunication(CommunicationState target, Duration duration, BACnetAddress source, String why) {
        CommunicationState previous;
        synchronized (communicationLock) {
            cancelCommunicationTimer();
            previous = communication;
            communication = target;
            if (open.getAsBoolean()) {
                node.communication(target);
            }
            long generation = ++communicationGeneration;
            if (target != CommunicationState.ENABLED && duration != null && open.getAsBoolean()) {
                try {
                    communicationTimer = scheduler.schedule(() -> expire(generation), duration.toMinutes(),
                            TimeUnit.MINUTES);
                } catch (RejectedExecutionException e) {
                    communicationTimer = null; // scheduler shut down: the server is closing
                }
            }
        }
        if (previous != target) {
            diagnostics.emit(Kind.STATE_CHANGED, source, "communication " + previous.name().toLowerCase(
                    java.util.Locale.ROOT) + " -> " + target.name().toLowerCase(java.util.Locale.ROOT) + " " + why);
        }
    }

    private void expire(long generation) {
        synchronized (communicationLock) {
            if (generation != communicationGeneration) {
                return; // superseded by a later request
            }
        }
        setCommunication(CommunicationState.ENABLED, null, null, "after the time duration");
    }

    /** Caller holds {@link #communicationLock}. */
    private void cancelCommunicationTimer() {
        if (communicationTimer != null) {
            communicationTimer.cancel(false);
            communicationTimer = null;
        }
    }

    /**
     * TimeSynchronization / UTCTimeSynchronization (receive thread): never answered; handed to the
     * application's listener, if any, on the callback executor.
     */
    void onTimeSync(BACnetAddress source, DeviceManagementCodec.TimeSync sync, boolean utc) {
        stats.timeSynchronizations.increment();
        Consumer<TimeSynchronization> listener = config.access().timeSyncListener();
        if (listener == null) {
            return;
        }
        diagnostics.emit(Kind.TIME_SYNCHRONIZATION, source, utc ? "utc-time-synchronization" : "time-synchronization");
        TimeSynchronization event = new TimeSynchronization(Instant.now(), source, sync.date(), sync.time(), utc);
        callback(() -> listener.accept(event));
    }
}
