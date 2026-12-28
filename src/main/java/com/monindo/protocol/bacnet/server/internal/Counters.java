package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.server.ServerStatistics;
import java.util.concurrent.atomic.LongAdder;

/**
 * Server counters (thread-safe).
 */
final class Counters {

    final LongAdder datagramsReceived = new LongAdder();
    final LongAdder datagramsSent = new LongAdder();
    final LongAdder datagramsDropped = new LongAdder();
    final LongAdder requestsServed = new LongAdder();
    final LongAdder requestsRejected = new LongAdder();
    final LongAdder requestsDropped = new LongAdder();
    final LongAdder duplicateRequests = new LongAdder();
    final LongAdder writesAccepted = new LongAdder();
    final LongAdder writesDenied = new LongAdder();
    final LongAdder iAmSent = new LongAdder();
    final LongAdder covNotificationsSent = new LongAdder();
    final LongAdder covNotificationsFailed = new LongAdder();
    final LongAdder segmentedResponses = new LongAdder();
    final LongAdder networkErrors = new LongAdder();
    final LongAdder eventsSuppressed = new LongAdder();
    final LongAdder listenerFailures = new LongAdder();
    final LongAdder deviceControlAccepted = new LongAdder();
    final LongAdder deviceControlDenied = new LongAdder();
    final LongAdder timeSynchronizations = new LongAdder();
    final LongAdder objectManagementAccepted = new LongAdder();
    final LongAdder objectManagementDenied = new LongAdder();
    final LongAdder fileWritesAccepted = new LongAdder();
    final LongAdder fileWritesDenied = new LongAdder();
    final LongAdder alarmAcknowledgementsAccepted = new LongAdder();
    final LongAdder alarmAcknowledgementsDenied = new LongAdder();
    final LongAdder stateStoreFailures = new LongAdder();
    final LongAdder eventNotificationsSent = new LongAdder();
    final LongAdder eventNotificationsFailed = new LongAdder();
    final LongAdder eventNotificationsDropped = new LongAdder();
    final LongAdder scheduledWrites = new LongAdder();
    final LongAdder scheduledWritesFailed = new LongAdder();
    final LongAdder timeSynchronizationsSent = new LongAdder();
    final LongAdder timeSynchronizationsFailed = new LongAdder();

    ServerStatistics snapshot(long activeSubscriptions, long objects) {
        return new ServerStatistics(datagramsReceived.sum(), datagramsSent.sum(), datagramsDropped.sum(),
                requestsServed.sum(), requestsRejected.sum(), requestsDropped.sum(), duplicateRequests.sum(),
                writesAccepted.sum(), writesDenied.sum(), iAmSent.sum(), covNotificationsSent.sum(),
                covNotificationsFailed.sum(), segmentedResponses.sum(), activeSubscriptions, objects,
                networkErrors.sum(), eventsSuppressed.sum(), listenerFailures.sum(), deviceControlAccepted.sum(),
                deviceControlDenied.sum(), timeSynchronizations.sum(), objectManagementAccepted.sum(),
                objectManagementDenied.sum(), fileWritesAccepted.sum(), fileWritesDenied.sum(),
                alarmAcknowledgementsAccepted.sum(), alarmAcknowledgementsDenied.sum(),
                stateStoreFailures.sum(), eventNotificationsSent.sum(), eventNotificationsFailed.sum(),
                eventNotificationsDropped.sum(), scheduledWrites.sum(), scheduledWritesFailed.sum(),
                timeSynchronizationsSent.sum(), timeSynchronizationsFailed.sum());
    }

}
