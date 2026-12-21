package com.monindo.protocol.bacnet.server;

/**
 * Counters since the server was built, and current gauges. Read with {@code BACnetServer.statistics()}.
 *
 * @param datagramsReceived       datagrams received
 * @param datagramsSent           datagrams sent
 * @param datagramsDropped        datagrams dropped (malformed, wrong length, own broadcast, peer filter, rate limit,
 *                                communication disabled, discarded by the router of a gateway node)
 * @param requestsServed          confirmed requests answered (ACK, Error, Reject or Abort)
 * @param requestsRejected        confirmed requests answered with Reject or Abort
 * @param requestsDropped         confirmed requests dropped by the queue bound or the request rate limit
 * @param duplicateRequests       retransmitted requests answered from the response cache, not executed again
 * @param writesAccepted          writes committed
 * @param writesDenied            writes refused by the write policy or by the {@link WriteHandler}
 * @param iAmSent                 I-Am and I-Have answers sent
 * @param covNotificationsSent    COV notifications sent
 * @param covNotificationsFailed  confirmed COV notifications not acknowledged after the retries
 * @param segmentedResponses      responses sent in segments
 * @param activeSubscriptions     gauge: COV subscriptions held
 * @param objects                 gauge: objects in the database (the Device object included)
 * @param networkErrors           socket errors
 * @param eventsSuppressed        diagnostic events not delivered because of the per-kind rate limit
 * @param listenerFailures        exceptions thrown by listeners, the write policy, the write handler or the write
 *                                listener
 * @param deviceControlAccepted   DeviceCommunicationControl and ReinitializeDevice requests executed
 * @param deviceControlDenied     DeviceCommunicationControl and ReinitializeDevice requests refused (policy, password,
 *                                unsupported state, no handler)
 * @param timeSynchronizations    TimeSynchronization and UTCTimeSynchronization received (delivered or not)
 * @param objectManagementAccepted CreateObject and DeleteObject requests executed
 * @param objectManagementDenied  CreateObject and DeleteObject requests refused by the object-management policy
 * @param fileWritesAccepted      AtomicWriteFile requests committed
 * @param fileWritesDenied        AtomicWriteFile requests refused by the file-write policy
 * @param alarmAcknowledgementsAccepted AcknowledgeAlarm requests applied
 * @param alarmAcknowledgementsDenied   AcknowledgeAlarm requests refused by the alarm-acknowledgement policy
 * @param stateStoreFailures      {@link StateStore} commits that failed or exceeded
 *                                {@link ServerLimits#stateCommitTimeout()}, and stored states skipped at start
 */
public record ServerStatistics(long datagramsReceived, long datagramsSent, long datagramsDropped, long requestsServed,
                               long requestsRejected, long requestsDropped, long duplicateRequests,
                               long writesAccepted, long writesDenied, long iAmSent, long covNotificationsSent,
                               long covNotificationsFailed, long segmentedResponses, long activeSubscriptions,
                               long objects, long networkErrors, long eventsSuppressed, long listenerFailures,
                               long deviceControlAccepted, long deviceControlDenied, long timeSynchronizations,
                               long objectManagementAccepted, long objectManagementDenied, long fileWritesAccepted,
                               long fileWritesDenied, long alarmAcknowledgementsAccepted,
                               long alarmAcknowledgementsDenied, long stateStoreFailures) {
}
