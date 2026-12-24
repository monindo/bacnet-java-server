package com.monindo.protocol.bacnet.server.internal;

import com.monindo.protocol.bacnet.BACnetAddress;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadFactory;
import java.util.function.Consumer;

/**
 * The bounded queue of confirmed requests and the workers that execute them. The workers are the scheduler's own
 * threads, or, in shared mode, tasks on an executor that several servers share (the virtual devices of one virtual
 * network): at most {@code workerCount} tasks of this scheduler run there at once, with the same ordering rules. A request that calls application code (a
 * write, a device management action, an object creation...) runs in the order received from its peer, one per peer,
 * and such requests never hold every worker: with more than one worker, one is always free for reads. With one worker,
 * execution is strictly in the order received.
 */
final class RequestScheduler {

    private record Job(BACnetAddress peer, boolean gated, Runnable task) {
    }

    private final int capacity;
    private final int workerCount;
    /** The most requests that call application code at once. */
    private final int maxGated;
    /** Told when a request task throws: a defect, which must not cost a worker or its slot. */
    private final Consumer<RuntimeException> failed;
    private final Object lock = new Object();
    private final LinkedList<Job> queue = new LinkedList<>();
    private final Set<BACnetAddress> busy = new HashSet<>();
    private final List<Thread> workers = new ArrayList<>();
    private int gated;
    private boolean stopped;
    /** The shared executor, or {@code null} when the scheduler has its own threads. */
    private Executor shared;
    /** Tasks of this scheduler running or waiting on the shared executor. */
    private int sharedTasks;
    /** Requests of this scheduler running on the shared executor now. */
    private int sharedRunning;

    RequestScheduler(int capacity, int workerCount, Consumer<RuntimeException> failed) {
        this.failed = failed;
        this.capacity = capacity;
        this.workerCount = workerCount;
        this.maxGated = Math.max(1, workerCount - 1);
    }

    /** Starts in shared mode: the requests run on {@code executor}, never more than the worker count at once. */
    void startShared(Executor executor) {
        synchronized (lock) {
            shared = executor;
        }
    }

    /**
     * Creates and starts the workers.
     *
     * @return {@code false} when the thread factory gave no thread; none runs then
     */
    boolean start(ThreadFactory factory) {
        synchronized (lock) {
            for (int i = 0; i < workerCount; i++) {
                Thread t = factory.newThread(this::work);
                if (t == null) {
                    workers.clear();
                    return false;
                }
                workers.add(t);
            }
            workers.forEach(Thread::start);
            return true;
        }
    }

    /** Queues a request; {@code false} when the queue is full or the scheduler is stopped. */
    boolean offer(BACnetAddress peer, boolean callsApplication, Runnable task) {
        synchronized (lock) {
            if (stopped || queue.size() >= capacity) {
                return false;
            }
            queue.add(new Job(peer, callsApplication, task));
            lock.notifyAll();
            if (shared != null) {
                submitShared();
            }
            return true;
        }
    }

    /** Adds a task on the shared executor while this scheduler has fewer than its worker count there. Lock held. */
    private void submitShared() {
        if (sharedTasks >= workerCount || sharedTasks >= queue.size() + sharedRunning) {
            return;
        }
        sharedTasks++;
        try {
            shared.execute(this::drainShared);
        } catch (RuntimeException e) {
            // Shut down, or an application's executor that fails: the queued requests wait for the next one.
            sharedTasks--;
        }
    }

    /** A task on the shared executor: runs the requests that may run now, then ends. */
    private void drainShared() {
        while (true) {
            Job job;
            synchronized (lock) {
                job = stopped ? null : next();
                if (job == null) {
                    sharedTasks--;
                    return;
                }
                sharedRunning++;
            }
            try {
                run(job);
            } finally {
                synchronized (lock) {
                    sharedRunning--;
                    if (job.gated()) {
                        gated--;
                        busy.remove(job.peer());
                    }
                    if (!stopped && !queue.isEmpty()) {
                        submitShared(); // a request that waited for this peer may run now
                    }
                }
            }
        }
    }

    /** Stops the workers and drops what is queued. Waits for a running request, up to two seconds in all. */
    void stop() {
        List<Thread> running;
        synchronized (lock) {
            stopped = true;
            queue.clear();
            running = List.copyOf(workers);
            lock.notifyAll();
        }
        running.forEach(Thread::interrupt);
        long deadline = System.nanoTime() + 2_000_000_000L;
        for (Thread t : running) {
            long left = (deadline - System.nanoTime()) / 1_000_000;
            if (t != Thread.currentThread() && left > 0) {
                try {
                    t.join(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private void work() {
        while (true) {
            Job job;
            synchronized (lock) {
                job = next();
                while (job == null && !stopped) {
                    try {
                        lock.wait();
                    } catch (InterruptedException e) {
                        // stop() sets "stopped" first. Else application code called by a request left the thread
                        // interrupted, which must not cost a worker.
                    }
                    job = next();
                }
                if (stopped) {
                    return;
                }
            }
            try {
                run(job);
            } finally {
                if (job.gated()) {
                    synchronized (lock) {
                        gated--;
                        busy.remove(job.peer());
                        lock.notifyAll();
                    }
                }
            }
        }
    }

    private void run(Job job) {
        try {
            job.task().run();
        } catch (RuntimeException e) {
            failed.accept(e);
        }
    }

    /** The oldest request that may run now, or {@code null}. Lock held. */
    private Job next() {
        for (Iterator<Job> it = queue.iterator(); it.hasNext(); ) {
            Job job = it.next();
            if (!job.gated()) {
                it.remove();
                return job;
            }
            if (gated < maxGated && !busy.contains(job.peer())) {
                it.remove();
                gated++;
                busy.add(job.peer());
                return job;
            }
        }
        return null;
    }
}
