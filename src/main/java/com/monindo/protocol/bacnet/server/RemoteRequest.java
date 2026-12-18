package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetAddress;
import java.time.Instant;
import java.util.Objects;

/**
 * A service request from the network, as a handler of the application receives it.
 *
 * @param time      when the request was received
 * @param peer      source address (not authenticated on BACnet/IP: it can be forged)
 * @param confirmed whether the requester waits for an answer
 * @param request   the decoded parameters
 * @param <T>       type of the parameters
 */
public record RemoteRequest<T>(Instant time, BACnetAddress peer, boolean confirmed, T request) {

    /**
     * Checks the components.
     *
     * @throws NullPointerException if {@code time}, {@code peer} or {@code request} is {@code null}
     */
    public RemoteRequest {
        Objects.requireNonNull(time, "time");
        Objects.requireNonNull(peer, "peer");
        Objects.requireNonNull(request, "request");
    }
}
