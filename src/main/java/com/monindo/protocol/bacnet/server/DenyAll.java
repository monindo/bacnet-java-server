package com.monindo.protocol.bacnet.server;

/**
 * The one instance of each policy's {@code denyAll()}, so that the server can tell its default from a policy that the
 * application wrote, and say so when it refuses a request. Not part of the API.
 */
final class DenyAll {

    static final WritePolicy WRITES = w -> false;
    static final DeviceControlPolicy DEVICE_CONTROL = r -> false;
    static final ObjectManagementPolicy OBJECT_MANAGEMENT = r -> false;
    static final ListElementPolicy LIST_ELEMENTS = c -> false;
    static final FileWritePolicy FILE_WRITES = r -> false;
    static final AlarmAcknowledgementPolicy ALARM_ACKNOWLEDGEMENTS = r -> false;

    private DenyAll() {
    }
}
