package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.BACnetValue;
import com.monindo.protocol.bacnet.ObjectIdentifier;
import java.time.Instant;
import java.util.Objects;

/**
 * An AtomicWriteFile (stream access) received by a {@link BACnetServer} from the network: given to the
 * {@link FileWritePolicy} before it is executed, and to the file-write listener once it was committed.
 *
 * @param time          when the request was received
 * @param peer          the source address of the request (not authenticated on BACnet/IP: it can be forged)
 * @param file          the File object written
 * @param startPosition the position of the first octet: -1 appends; in what the listener receives, where the data
 *                      was actually written
 * @param data          the octets written
 */
public record RemoteFileWrite(Instant time, BACnetAddress peer, ObjectIdentifier file, long startPosition,
                              BACnetValue.OctetString data) {

    public RemoteFileWrite {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(file, "file");
        Objects.requireNonNull(data, "data");
    }
}
