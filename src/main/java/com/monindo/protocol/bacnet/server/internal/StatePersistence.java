package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import com.monindo.protocol.bacnet.apdu.Apdu;
import com.monindo.protocol.bacnet.diagnostics.DiagnosticEvent.Kind;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.StoredState;
import com.monindo.protocol.bacnet.support.Diagnostics;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Commits the server's state to the application's {@link StateStore}. One request is committed at a time (one slot),
 * and every commit runs on one thread of its own, so a slow store never holds more than the request that is waiting for
 * it and the requests behind it, each for at most the commit timeout. The receive thread never comes here.
 *
 * <p>A commit that exceeds the timeout has an unknown outcome: its request is not answered, the slot stays taken and
 * later requests are refused at once until the store returns. Local changes are written by the same thread, at most
 * once a second, under the same slot.
 */
final class StatePersistence {

    /** Answer to a request: what is left to do once the outcome of its commit is known. */
    @FunctionalInterface
    interface Completion {
        /**
         * @param committed whether the changes were applied
         * @param late      the request timed out: nothing more of it may be executed
         * @return the answer, or {@code null} when the caller goes on with the rest of the request (never when late)
         */
        Answer complete(boolean committed, boolean late);
    }

    /** Validates a request on a transaction, under the database lock. */
    @FunctionalInterface
    interface Work {
        Completion stage(StateTransaction transaction);
    }

    /** Sends the answer of a request whose commit ended after the timeout. */
    @FunctionalInterface
    interface LateAnswer {
        void send(BACnetAddress source, Apdu.ConfirmedRequest request, long startedNanos, Answer answer);
    }

    private static final long FLUSH_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(1);

    private enum Outcome { WAITING, DONE, ABANDONED }

    /** A commit handed to the committer thread. */
    private static final class Job {
        final StateBatch batch;
        final CountDownLatch done = new CountDownLatch(1);
        /** What to do when the commit ends after its request gave up. Guarded by this. */
        java.util.function.Consumer<Boolean> late;
        Outcome outcome = Outcome.WAITING;
        boolean ok;

        Job(StateBatch batch) {
            this.batch = batch;
        }
    }

    private final StateStore store;
    private final ObjectDatabase database;
    private final Counters stats;
    private final Diagnostics diagnostics;
    private final LateAnswer lateAnswer;
    private final long timeoutNanos;
    private final Semaphore slot = new Semaphore(1, true);
    /** Guards {@link #job} and {@link #flushRequested}, and wakes the committer and those waiting for a flush. */
    private final Object monitor = new Object();
    private Job job;
    private boolean flushRequested;
    private volatile boolean stopping;
    private volatile boolean closed;
    /** A commit whose request gave up is still running. */
    private volatile boolean abandoned;
    /** {@link System#nanoTime()} when the running store call began, or 0. */
    private volatile long callStarted;
    private long lastFlush = System.nanoTime() - FLUSH_INTERVAL_NANOS;
    private Thread committer;
    private boolean loaded;

    StatePersistence(StateStore store, ObjectDatabase database, Counters stats, Diagnostics diagnostics,
                     long timeoutNanos, LateAnswer lateAnswer) {
        this.store = store;
        this.database = database;
        this.stats = stats;
        this.diagnostics = diagnostics;
        this.timeoutNanos = timeoutNanos;
        this.lateAnswer = lateAnswer;
    }

    // ---- lifecycle ----------------------------------------------------------------------------------------------

    /** Loads the stored states into the objects, once. Called by {@code start()} before any request. */
    void restore() {
        if (loaded) {
            return;
        }
        List<StoredState> states;
        try {
            states = List.copyOf(store.load());
        } catch (IOException e) {
            throw new UncheckedIOException("the state store could not be loaded", e);
        }
        int skipped = database.locked(() -> {
            DatabaseState state = new DatabaseState(database);
            int n = state.restore(states);
            database.state = state;
            return n;
        });
        loaded = true;
        if (skipped > 0) {
            stats.stateStoreFailures.add(skipped);
            diagnostics.emit(Kind.STATE_CHANGED, null, "state store: " + skipped + " stored states left out");
        }
    }

    /** Starts the committer thread; {@code false} when the factory gave none. */
    boolean start(ThreadFactory factory) {
        Thread t = factory.newThread(this::run);
        if (t == null) {
            return false;
        }
        committer = t;
        if (!t.isAlive()) {
            t.setDaemon(true); // a store that never returns must not keep the JVM alive
        }
        t.start();
        return true;
    }

    /**
     * Writes the pending local changes, waiting at most the commit timeout. A failure is reported as a diagnostic.
     */
    void drain() {
        if (committer == null || Thread.currentThread() == committer) {
            return;
        }
        long deadline = System.nanoTime() + timeoutNanos;
        boolean pending;
        synchronized (monitor) {
            flushRequested = true;
            monitor.notifyAll();
            try {
                long left = deadline - System.nanoTime();
                while (flushRequested && !stopping && left > 0) {
                    TimeUnit.NANOSECONDS.timedWait(monitor, left);
                    left = deadline - System.nanoTime();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            pending = flushRequested;
        }
        if (pending) {
            diagnostics.emit(Kind.STATE_CHANGED, null, "state store: pending changes not written");
        }
    }

    /** Writes what is pending if asked to, then stops the committer thread; a hanging store call is abandoned. */
    void close(boolean flush) {
        if (flush) {
            drain();
        }
        closed = true;
        stopping = true;
        synchronized (monitor) {
            monitor.notifyAll();
        }
        if (committer != null && Thread.currentThread() != committer) {
            committer.interrupt();
            try {
                committer.join(1_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Erases the store; {@link #close(boolean)} first. */
    void erase() throws IOException {
        store.erase();
        if (committer != null && committer.isAlive() && callStarted != 0) {
            throw new IOException("a commit of the state store is still running: stored state may remain");
        }
    }

    // ---- requests (request workers) -----------------------------------------------------------------------------

    private boolean stalled() {
        long started = callStarted;
        return abandoned || started != 0 && System.nanoTime() - started >= timeoutNanos;
    }

    /**
     * Stages, commits and publishes one request.
     *
     * @param busy the answer when the store cannot take the request: nothing of it is executed
     * @return the answer; {@link Answer#NONE} when the commit did not finish in time; {@code null} when the completion
     *         asks the caller to go on
     */
    Answer execute(BACnetAddress source, Apdu.ConfirmedRequest request, Supplier<Answer> busy, Work work) {
        long started = System.nanoTime();
        try {
            if (stopping || stalled() || !slot.tryAcquire(timeoutNanos, TimeUnit.NANOSECONDS)) {
                return busy.get();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Answer.NONE; // the server is closing
        }
        boolean release = true;
        StateTransaction tx = null;
        try {
            if (stopping || stalled()) {
                return busy.get();
            }
            StateTransaction[] opened = new StateTransaction[1];
            StateBatch[] batch = new StateBatch[1];
            Completion[] completion = new Completion[1];
            database.locked(() -> {
                opened[0] = new StateTransaction(database, database.state);
                database.state.pending = opened[0];
                completion[0] = work.stage(opened[0]);
                batch[0] = opened[0].batch();
                return null;
            });
            tx = opened[0];
            if (batch[0] == null) {
                publish(tx);
                return completion[0].complete(true, false);
            }
            if (tx.tooLarge()) {
                failure("state store: a state is too large to be stored");
                fail(tx);
                return completion[0].complete(false, false);
            }
            Job commit = new Job(batch[0]);
            StateTransaction staged = tx;
            Completion after = completion[0];
            commit.late = ok -> finishLate(staged, after, ok, source, request, started);
            synchronized (monitor) {
                job = commit;
                monitor.notifyAll();
            }
            boolean finished = await(commit);
            if (!finished) {
                release = false; // the commit keeps the slot until it ends
                if (!Thread.currentThread().isInterrupted()) { // else the server is closing
                    failure("state store: commit not finished in time, request not answered");
                }
                return Answer.NONE;
            }
            if (commit.ok) {
                publish(tx);
                return completion[0].complete(true, false);
            }
            failure("state store: commit failed, request refused");
            fail(tx);
            return completion[0].complete(false, false);
        } finally {
            if (release) {
                end();
            }
        }
    }

    private boolean await(Job commit) {
        boolean finished = false;
        try {
            finished = commit.done.await(timeoutNanos, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // the server is closing
        }
        synchronized (commit) {
            if (finished || commit.outcome == Outcome.DONE) { // it may end between the wait and here
                return true;
            }
            commit.outcome = Outcome.ABANDONED;
            abandoned = true;
            return false;
        }
    }

    private void publish(StateTransaction tx) {
        database.locked(tx::publish).forEach(Runnable::run);
    }

    private void fail(StateTransaction tx) {
        database.locked(() -> {
            tx.failed();
            return null;
        });
    }

    private void end() {
        database.locked(() -> {
            database.state.pending = null;
            return null;
        });
        slot.release();
    }

    private void failure(String what) {
        stats.stateStoreFailures.increment();
        diagnostics.emit(Kind.STATE_CHANGED, null, what);
    }

    // ---- committer thread ---------------------------------------------------------------------------------------

    private void run() {
        while (true) {
            Job next;
            synchronized (monitor) {
                if (job == null && !stopping) {
                    try {
                        monitor.wait(flushRequested ? 10 : 250);
                    } catch (InterruptedException e) {
                        // close(): the loop condition decides
                    }
                }
                next = job;
                job = null;
            }
            if (next == null && stopping) {
                return;
            }
            try {
                if (next != null) {
                    commit(next);
                } else {
                    flushIfDue();
                }
            } catch (RuntimeException e) { // the thread must survive: every later commit depends on it
                failure("state store: internal failure: " + e.getClass().getSimpleName());
            }
        }
    }

    /** One store call; {@code true} when it succeeded. */
    private boolean call(StateBatch batch) {
        callStarted = Math.max(1, System.nanoTime());
        try {
            store.commit(batch);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        } finally {
            callStarted = 0;
        }
    }

    private void commit(Job next) {
        boolean ok = false;
        try {
            ok = call(next.batch);
        } finally {
            java.util.function.Consumer<Boolean> late = null;
            synchronized (next) {
                next.ok = ok;
                if (next.outcome == Outcome.ABANDONED) {
                    late = next.late;
                } else {
                    next.outcome = Outcome.DONE;
                }
            }
            next.done.countDown();
            if (late != null) {
                late.accept(ok);
            }
        }
    }

    /** The end of a commit whose request gave up: memory follows the store. */
    private void finishLate(StateTransaction tx, Completion completion, boolean ok, BACnetAddress source,
                            Apdu.ConfirmedRequest request, long started) {
        Answer answer = null;
        try {
            if (!closed) {
                if (ok) {
                    publish(tx);
                } else {
                    fail(tx);
                }
                answer = completion.complete(ok, true);
            }
        } catch (RuntimeException e) {
            diagnostics.emit(Kind.CALLBACK_FAILURE, source, "late request failed: " + e.getClass().getSimpleName());
        } finally {
            abandoned = false;
            end();
        }
        if (answer != null) {
            lateAnswer.send(source, request, started, answer);
        }
    }

    private void flushIfDue() {
        boolean requested = flushRequested();
        if (!requested && System.nanoTime() - lastFlush < FLUSH_INTERVAL_NANOS) {
            return;
        }
        if (database.state == null || !database.locked(() -> {
            database.state.trendsDue(requested);
            return database.state.hasDirty();
        })) {
            flushed();
            return;
        }
        if (!slot.tryAcquire()) {
            return; // a request is being committed: its batch goes first
        }
        try {
            lastFlush = System.nanoTime();
            StateBatch batch = database.locked(() -> database.state.takeDirty(
                    () -> failure("state store: a state is too large to be stored")));
            if (batch == null) {
                return;
            }
            boolean ok = call(batch);
            database.locked(() -> {
                if (ok) {
                    database.state.committed(batch);
                } else {
                    database.state.failed(batch);
                }
                return null;
            });
            if (!ok) {
                failure("state store: local changes could not be written, they are tried again");
            }
        } finally {
            slot.release();
            flushed();
        }
    }

    private boolean flushRequested() {
        synchronized (monitor) {
            return flushRequested;
        }
    }

    private void flushed() {
        synchronized (monitor) {
            flushRequested = false;
            monitor.notifyAll();
        }
    }
}
