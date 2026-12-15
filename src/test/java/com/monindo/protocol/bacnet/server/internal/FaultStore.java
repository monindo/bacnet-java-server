package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.ObjectIdentifier;
import com.monindo.protocol.bacnet.server.StateBatch;
import com.monindo.protocol.bacnet.server.StateStore;
import com.monindo.protocol.bacnet.server.StoredState;
import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A state store in memory that can fail, hang or be slow. */
final class FaultStore implements StateStore {

    final Map<ObjectIdentifier, byte[]> states = new LinkedHashMap<>();
    /** Every batch given to commit, applied or not. */
    final List<StateBatch> batches = new CopyOnWriteArrayList<>();
    final AtomicInteger commits = new AtomicInteger();
    final AtomicInteger erased = new AtomicInteger();
    /** Commits that throw. */
    volatile boolean fail;
    volatile boolean failLoad;
    /** Non-null: commits wait here. */
    private volatile CountDownLatch gate;
    /** A permit for each commit that reached the gate. */
    private final Semaphore held = new Semaphore(0);
    /** An interrupt does not end a wait at the gate. */
    volatile boolean ignoreInterrupt;

    void hang() {
        held.drainPermits();
        gate = new CountDownLatch(1);
    }

    void release() {
        CountDownLatch g = gate;
        gate = null;
        if (g != null) {
            g.countDown();
        }
    }

    /** Waits until a commit is held at the gate. */
    void awaitHeld() throws InterruptedException {
        if (!held.tryAcquire(5, TimeUnit.SECONDS)) {
            throw new AssertionError("no commit reached the store");
        }
    }

    @Override
    public synchronized List<StoredState> load() throws IOException {
        if (failLoad) {
            throw new IOException("no storage");
        }
        List<StoredState> out = new ArrayList<>();
        states.forEach((id, state) -> out.add(new StoredState(id, state)));
        return out;
    }

    @Override
    public void commit(StateBatch batch) throws IOException {
        batches.add(batch);
        commits.incrementAndGet();
        CountDownLatch g = gate;
        if (g != null) {
            held.release();
            boolean interrupted = false;
            while (true) {
                try {
                    g.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                    if (!ignoreInterrupt) {
                        throw new IOException("interrupted");
                    }
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
        if (fail) {
            throw new IOException("disk full");
        }
        synchronized (this) {
            batch.removes().forEach(states::remove);
            batch.saves().forEach(s -> states.put(s.object(), s.state()));
        }
    }

    @Override
    public synchronized void erase() {
        erased.incrementAndGet();
        states.clear();
    }

    synchronized boolean holds(ObjectIdentifier id) {
        return states.containsKey(id);
    }

    synchronized byte[] state(ObjectIdentifier id) {
        byte[] s = states.get(id);
        return s == null ? null : s.clone();
    }
}
