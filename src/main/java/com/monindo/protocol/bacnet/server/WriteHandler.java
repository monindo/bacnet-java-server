package com.monindo.protocol.bacnet.server;

import com.monindo.protocol.bacnet.BACnetError;
import java.util.Optional;
import java.util.concurrent.CompletionStage;

/**
 * Carries out a write from the network before the server applies and answers it. With a handler, a write that the
 * application cannot carry out, such as a command that the plant refuses, is answered with an Error and changes
 * nothing. Without one, the server applies each permitted write and answers at once (the default).
 *
 * {@snippet class=JavadocSnippetsTest region=write-handler}
 *
 * <h2 id="when">When the server asks the handler</h2>
 * The server asks the handler for each WriteProperty, and for each element of a WritePropertyMultiple, after the
 * {@link WritePolicy} permitted it and after the property model accepted its datatype and range on a private copy of
 * the object. The handler never sees a write that the server would refuse. The server does not ask it for a write
 * to the Device object or to a Network Port object; those writes are applied as without a handler.
 *
 * <p>The outcome of the stage decides the answer:
 *
 * <table class="striped">
 *   <caption>Outcome of the handler and answer of the server</caption>
 *   <thead>
 *     <tr><th scope="col">The stage</th><th scope="col">The server</th></tr>
 *   </thead>
 *   <tbody>
 *     <tr><th scope="row">completes with an empty {@code Optional}</th>
 *         <td>applies the write, then answers it as without a handler</td></tr>
 *     <tr><th scope="row">completes with an error</th>
 *         <td>answers with that error and applies nothing</td></tr>
 *     <tr><th scope="row">completes exceptionally, or {@code handle} throws or returns {@code null}</th>
 *         <td>answers device / operational-problem and applies nothing</td></tr>
 *     <tr><th scope="row">does not complete within {@link ServerLimits#maxWriteHandlerTime()}</th>
 *         <td>answers device / operational-problem and applies nothing, also when the stage completes later</td></tr>
 *   </tbody>
 * </table>
 *
 * <p>A write that the handler accepted can still fail when the server applies it, if a local change or another
 * write changed the object in the meantime: the server then answers with the error of the property model. In a
 * WritePropertyMultiple, the first refused element ends the request, and the elements before it stay applied, as for
 * any other error of that service. With a {@link StateStore}, the server asks the handler for each element before it
 * commits the request.
 *
 * <h2 id="threads">Threads</h2>
 * The server calls {@code handle} on a request worker, and that worker waits for the stage. Return the stage at once
 * and do the work on an executor of the application. Requests that ask a policy run in order for one peer, so a
 * slow handler delays the later requests of the same peer; it never delays a read. A retransmission of the request
 * while the handler works is ignored: the server answers the request once. Make the handler thread-safe: the
 * server can call it from several workers at once, for different peers.
 *
 * <p>A client sends the request again when no answer comes within its APDU timeout, often three seconds, and gives
 * up after a few retries. Keep the work, and {@link ServerLimits#maxWriteHandlerTime()}, shorter than that timeout.
 *
 * @see BACnetServer.Builder#writeHandler(WriteHandler)
 */
@FunctionalInterface
public interface WriteHandler {

    /**
     * Carries out one permitted write, or refuses it.
     *
     * @param write the write, as the server will apply it; the same record that the write listener receives
     * @return a stage that completes with an empty {@code Optional} to apply the write, or with the error that the
     *         server answers instead (an error class and code, such as property / value-out-of-range)
     */
    CompletionStage<Optional<BACnetError>> handle(RemoteWrite write);
}
