package com.textrelay.calls;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledThreadPoolExecutor;

/**
 * The one thread a phone's calls run on. What goes wrong in one task is written down and never stops the next: a
 * scheduled task's exception would otherwise vanish, and the call with it.
 */
public final class CallThread extends ScheduledThreadPoolExecutor {
    /** The last thing that went wrong, for the report a person can copy. */
    private volatile String trouble = "";

    public CallThread(String name) {
        super(1, r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        setRemoveOnCancelPolicy(true);
    }

    @Override
    protected void afterExecute(Runnable r, Throwable t) {
        super.afterExecute(r, t);
        if (t == null && r instanceof Future && ((Future<?>) r).isDone()) {
            try {
                ((Future<?>) r).get();
            } catch (CancellationException e) {
                return;
            } catch (ExecutionException e) {
                t = e.getCause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        if (t == null) return;
        StackTraceElement[] at = t.getStackTrace();
        trouble = t + (at.length > 0 ? " at " + at[0] : "");
        Log.e("PaigrCalls", "on the calls' thread", t);
    }

    public String trouble() {
        return trouble;
    }

    /** What happened lately, for that report: when, and a few words. Never a number or a name. */
    private final ArrayDeque<String> story = new ArrayDeque<>();

    public void note(String what) {
        Log.i("PaigrCalls", what);
        String line = new SimpleDateFormat("MMM d HH:mm:ss.S", Locale.US).format(new Date()) + "  " + what;
        synchronized (story) {
            story.add(line);
            while (story.size() > 60) story.poll();
        }
    }

    public String story() {
        synchronized (story) {
            return String.join("\n", story);
        }
    }
}
