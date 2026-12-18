package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.codec.DecodeLimits;
import com.monindo.protocol.bacnet.support.Diagnostics;
import java.util.concurrent.Executor;

/** The parts of one server that its service handlers use. {@code persistence} is {@code null} without a store. */
record ServerContext(ServerConfig config, DecodeLimits decodeLimits, ObjectDatabase database, Counters stats,
                     Diagnostics diagnostics, Executor callbackExecutor, StatePersistence persistence,
                     com.monindo.protocol.bacnet.node.internal.DefaultBACnetNode node) {
}
