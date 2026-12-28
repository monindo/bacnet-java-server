package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.type.Destination;
import com.monindo.protocol.bacnet.type.Recipient;

/** Where one notification goes, and with which process identifier and service. */
record Target(Recipient recipient, long processIdentifier, boolean confirmed) {

    static Target of(Destination d) {
        return new Target(d.recipient(), d.processIdentifier(), d.issueConfirmedNotifications());
    }

    /** A recipient in a diagnostic event. */
    static String text(Recipient recipient) {
        return switch (recipient) {
            case Recipient.OfDevice d -> d.value().toString();
            case Recipient.OfAddress a -> "network " + a.value().networkNumber() + " address "
                    + a.value().macAddress();
            case Recipient.Unknown u -> "unknown";
        };
    }

    @Override
    public String toString() {
        return text(recipient) + " (process " + processIdentifier + ")";
    }
}
