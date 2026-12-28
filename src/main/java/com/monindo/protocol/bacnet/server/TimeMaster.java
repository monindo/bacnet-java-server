package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.type.Address;
import com.monindo.protocol.bacnet.type.Recipient;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The time master function of a server: it sends the time of its {@linkplain BACnetServer.Builder#clock clock} to other
 * devices, periodically and on request. {@link BACnetServer.Builder#timeMaster} takes it. Immutable.
 *
 * {@snippet class=JavadocSnippetsTest region=time-master}
 *
 * <h2 id="recipients">Recipients</h2>
 * There are two lists. The {@linkplain #recipients() first list} gets TimeSynchronization, with the local time of the
 * server: for devices in the same time zone. The {@linkplain #utcRecipients() second list} gets UTCTimeSynchronization: a
 * device that knows its UTC_Offset calculates its local time from it. Give each device in one list only.
 *
 * <p>A recipient is a device, an address, or {@link #LOCAL_BROADCAST}. The server finds the address of a device with Who-Is
 * and I-Am. The time is read when the message leaves, so the search does not make the time old.
 *
 * <h2 id="schedule">When the server sends</h2>
 *
 * <table class="striped">
 *   <caption>The interval and its alignment</caption>
 *   <thead>
 *     <tr><th scope="col">Settings</th><th scope="col">The server sends</th></tr>
 *   </thead>
 *   <tbody>
 *     <tr><th scope="row">an interval of zero (the default)</th>
 *         <td>only when the application calls {@link BACnetServer#sendTimeSynchronization()}</td></tr>
 *     <tr><th scope="row">an interval, not aligned</th>
 *         <td>at {@link BACnetServer#start()}, then once in each interval</td></tr>
 *     <tr><th scope="row">an interval that divides a day, aligned</th>
 *         <td>at the offset after the start of the hour or of the day, in local time: with 60 minutes and an offset of
 *         5 minutes, at 10:05, 11:05, 12:05</td></tr>
 *   </tbody>
 * </table>
 *
 * <p>When a change to daylight saving time skips the time of an aligned message, the server sends it at the change. After
 * a change of the interval, of the alignment or of the offset, the first message comes at the next aligned time, or after
 * one interval.
 *
 * <h2 id="network">What the network can change</h2>
 * The Device object has the five properties of the function: Time_Synchronization_Recipients,
 * UTC_Time_Synchronization_Recipients, Time_Synchronization_Interval, Align_Intervals and Interval_Offset. A client can
 * change them when the {@link WritePolicy} permits it, and add or remove a recipient when the {@link ListElementPolicy}
 * does. Both refuse by default. The settings here are then the first values, and a {@link StateStore} keeps the changes.
 *
 * <p>Security effect: a client with this permission makes the server send messages to other hosts. A broadcast address from
 * the network also needs {@link BACnetServer.Builder#allowBroadcastRecipients}. The settings of the application can have
 * one always. Nobody answers or authenticates a time synchronization: a wrong clock of the server makes each recipient
 * wrong.
 */
public final class TimeMaster {

    /** Every device of the local network of the server, as a recipient. */
    public static final Recipient LOCAL_BROADCAST =
            new Recipient.OfAddress(new Address(0, new BACnetValue.OctetString(new byte[0])));

    private static final long MINUTES_PER_DAY = 1_440;
    private static final long MAX_MINUTES = 0xFFFF_FFFFL;

    private final List<Recipient> recipients;
    private final List<Recipient> utcRecipients;
    private final Duration interval;
    private final Duration offset;

    private TimeMaster(Builder b) {
        this.recipients = b.recipients;
        this.utcRecipients = b.utcRecipients;
        this.interval = b.interval;
        this.offset = b.offset;
    }

    /**
     * Makes a builder. Without other settings, the lists are empty and the server sends nothing until a client that has the
     * permission writes the properties.
     *
     * @return a new builder
     */
    public static Builder builder() {
        return new Builder();
    }

    /**
     * The first value of Time_Synchronization_Recipients: who gets TimeSynchronization, with the local time.
     *
     * @return the recipients, in an unmodifiable list
     */
    public List<Recipient> recipients() {
        return recipients;
    }

    /**
     * The first value of UTC_Time_Synchronization_Recipients: who gets UTCTimeSynchronization.
     *
     * @return the recipients, in an unmodifiable list
     */
    public List<Recipient> utcRecipients() {
        return utcRecipients;
    }

    /**
     * The first value of Time_Synchronization_Interval.
     *
     * @return whole minutes; zero when the server sends nothing periodically
     */
    public Duration interval() {
        return interval;
    }

    /**
     * The first value of Interval_Offset, when Align_Intervals is TRUE.
     *
     * @return whole minutes after the start of the hour or of the day; empty when the messages are not aligned
     */
    public Optional<Duration> alignedOffset() {
        return Optional.ofNullable(offset);
    }

    /** Builds a {@link TimeMaster}. Not thread-safe. */
    public static final class Builder {
        private List<Recipient> recipients = List.of();
        private List<Recipient> utcRecipients = List.of();
        private Duration interval = Duration.ZERO;
        private Duration offset;

        private Builder() {
        }

        /**
         * Sets who gets TimeSynchronization, with the local time of the server. Default: nobody.
         *
         * @param recipients at most {@link ServerLimits#maxRecipientsPerClass()} recipients; the builder keeps a copy
         * @return this builder
         * @throws NullPointerException if the list or an element is {@code null}
         */
        public Builder recipients(List<Recipient> recipients) {
            this.recipients = List.copyOf(recipients);
            return this;
        }

        /**
         * Sets who gets UTCTimeSynchronization. Default: nobody.
         *
         * @param recipients at most {@link ServerLimits#maxRecipientsPerClass()} recipients; the builder keeps a copy
         * @return this builder
         * @throws NullPointerException if the list or an element is {@code null}
         */
        public Builder utcRecipients(List<Recipient> recipients) {
            this.utcRecipients = List.copyOf(recipients);
            return this;
        }

        /**
         * Sets the time between two messages. Default zero: the server sends nothing periodically.
         *
         * @param interval whole minutes, 0 to 4294967295
         * @return this builder
         * @throws IllegalArgumentException if the interval is not whole minutes, or is out of range
         */
        public Builder interval(Duration interval) {
            this.interval = minutes(interval, "interval");
            return this;
        }

        /**
         * Aligns the messages to the hour or to the day. Default: not aligned.
         *
         * @param offset the time after the start of the hour or of the day, in whole minutes, 0 to 4294967295; a value
         *               above the interval counts modulo the interval
         * @return this builder
         * @throws IllegalArgumentException if the offset is not whole minutes, or is out of range
         */
        public Builder alignIntervals(Duration offset) {
            this.offset = minutes(offset, "offset");
            return this;
        }

        private static Duration minutes(Duration d, String what) {
            Objects.requireNonNull(d, what);
            if (d.isNegative() || !d.equals(Duration.ofMinutes(d.toMinutes())) || d.toMinutes() > MAX_MINUTES) {
                throw new IllegalArgumentException(what + " must be whole minutes, 0 to " + MAX_MINUTES + ": " + d);
            }
            return d;
        }

        /**
         * Makes the settings.
         *
         * @return the settings
         * @throws IllegalArgumentException if the messages are aligned with an interval that does not divide a day
         */
        public TimeMaster build() {
            if (offset != null && !interval.isZero() && MINUTES_PER_DAY % interval.toMinutes() != 0) {
                throw new IllegalArgumentException("alignIntervals(..) needs an interval that divides a day: " + interval);
            }
            return new TimeMaster(this);
        }
    }
}
