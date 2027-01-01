package com.textrelay.calls;

import java.util.Collections;
import java.util.List;
import java.util.PriorityQueue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Callable;
import java.util.concurrent.Delayed;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** A thread whose time the test moves: what's due runs when it's told to, in order, on the test's own thread. */
public final class TestClock extends AbstractExecutorService implements ScheduledExecutorService {
    private final PriorityQueue<Task> tasks = new PriorityQueue<>();
    private long now, seq;
    private boolean running;

    private final class Task implements ScheduledFuture<Object> {
        final Runnable r;
        final long at, n = seq++;
        boolean cancelled, done;

        Task(Runnable r, long at) {
            this.r = r;
            this.at = at;
        }

        @Override
        public long getDelay(TimeUnit unit) {
            return unit.convert(at - now, TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed o) {
            Task t = (Task) o;
            return at != t.at ? Long.compare(at, t.at) : Long.compare(n, t.n);
        }

        @Override
        public boolean cancel(boolean interrupt) {
            boolean was = !cancelled && !done;
            cancelled = true;
            return was;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public boolean isDone() {
            return done || cancelled;
        }

        @Override
        public Object get() {
            return null;
        }

        @Override
        public Object get(long t, TimeUnit u) {
            return null;
        }
    }

    /** Moves time on, running what comes due. */
    public void advance(long ms) {
        long until = now + ms;
        run(until);
        now = until;
    }

    /** Milliseconds since the test began. */
    public long now() {
        return now;
    }

    /** Runs what's due now. */
    public void run() {
        run(now);
    }

    private void run(long until) {
        if (running) return;
        running = true;
        try {
            while (!tasks.isEmpty() && tasks.peek().at <= until) {
                Task t = tasks.poll();
                if (t.cancelled) continue;
                now = Math.max(now, t.at);
                t.r.run();
                t.done = true;
            }
        } finally {
            running = false;
        }
    }

    @Override
    public void execute(Runnable r) {
        tasks.add(new Task(r, now));
    }

    @Override
    public ScheduledFuture<?> schedule(Runnable r, long delay, TimeUnit unit) {
        Task t = new Task(r, now + unit.toMillis(delay));
        tasks.add(t);
        return t;
    }

    @Override
    public <V> ScheduledFuture<V> schedule(Callable<V> c, long delay, TimeUnit unit) {
        throw new UnsupportedOperationException();
    }

    @Override
    public ScheduledFuture<?> scheduleAtFixedRate(Runnable r, long initial, long period, TimeUnit unit) {
        Task[] last = new Task[1];
        Runnable again = new Runnable() {
            @Override
            public void run() {
                r.run();
                if (!last[0].cancelled) tasks.add(new Task(this, now + unit.toMillis(period)));
            }
        };
        last[0] = new Task(again, now + unit.toMillis(initial));
        tasks.add(last[0]);
        return last[0];
    }

    @Override
    public ScheduledFuture<?> scheduleWithFixedDelay(Runnable r, long initial, long delay, TimeUnit unit) {
        return scheduleAtFixedRate(r, initial, delay, unit);
    }

    @Override
    public void shutdown() {
        tasks.clear();
    }

    @Override
    public List<Runnable> shutdownNow() {
        tasks.clear();
        return Collections.emptyList();
    }

    @Override
    public boolean isShutdown() {
        return false;
    }

    @Override
    public boolean isTerminated() {
        return false;
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) {
        return true;
    }
}
