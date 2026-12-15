package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.codec.DecodeException;

/** Executes one confirmed request of the services it is registered for, and returns the answer. */
@FunctionalInterface
interface ConfirmedHandler {

    Answer handle(BACnetAddress source, Apdu.ConfirmedRequest request) throws DecodeException;
}
