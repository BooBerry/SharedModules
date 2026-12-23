package com.liskovsoft.sharedutils.rx;

import androidx.annotation.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A task the full pool can't take runs on another thread (one of MAX_THREADS more by default, waiting for one when all are busy), never on
 * the one that submitted it. With ThreadPoolExecutor.CallerRunsPolicy, a subscription made on the main thread ran there while the pool was
 * full (e.g. while the sections loaded), and its work that waits (a request, a poToken) froze the app: an ANR.
 * <p>
 * They were Schedulers.io()'s threads, which grow without a limit: electriceel's KBRKV6MW had 292 of them after half an hour of browsing on
 * a stick short of memory, and crashed in native code three minutes later. Where the tasks came from is kept for a minute (see #describe).
 */
final class OverflowPolicy implements RejectedExecutionHandler {
    /**
     * Many: a task may wait for another one that's still to run
     */
    private static final int MAX_THREADS = 64;
    private static final long KEEP_ALIVE_SEC = 30;
    private static final long WINDOW_MS = 60_000;
    /**
     * The places kept: more in a minute are only counted
     */
    private static final int MAX_PLACES = 256;
    private static final int MAX_DESCRIBED = 5;
    private static final String APP_PREFIX = "com.liskovsoft.";
    private static final String RX_PREFIX = "com.liskovsoft.sharedutils.rx.";
    /**
     * When (System.nanoTime, in ms) and where each task of the last minute came from
     */
    private static final Deque<Place> sPlaces = new ArrayDeque<>();
    private final Executor mOverflow;

    private static final class Place {
        final long atMs;
        final String name;

        Place(long atMs, String name) {
            this.atMs = atMs;
            this.name = name;
        }
    }

    OverflowPolicy() {
        this(createExecutor());
    }

    /**
     * @param overflow where the tasks the pool can't take run
     */
    OverflowPolicy(Executor overflow) {
        mOverflow = overflow;
    }

    private static Executor createExecutor() {
        AtomicInteger count = new AtomicInteger();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(MAX_THREADS, MAX_THREADS, KEEP_ALIVE_SEC, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(), task -> {
            Thread thread = new Thread(task, "RxOverflow-" + count.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        executor.allowCoreThreadTimeOut(true);

        return executor;
    }

    @Override
    public void rejectedExecution(Runnable task, ThreadPoolExecutor executor) {
        if (executor.isShutdown()) {
            throw new RejectedExecutionException("The pool is shut down");
        }

        remember(findPlace(new Throwable().getStackTrace()));
        mOverflow.execute(task);
    }

    private static void remember(String place) {
        long nowMs = nowMs();

        synchronized (sPlaces) {
            prune(nowMs);

            if (sPlaces.size() >= MAX_PLACES) {
                sPlaces.removeFirst();
            }

            sPlaces.addLast(new Place(nowMs, place));
        }
    }

    /**
     * The tasks of the last minute the pool couldn't take, by where they were subscribed, the most first, e.g. "31 VideoLoaderController
     * .prefetch, 12 ImageRefresh.load". Null for none.
     */
    @Nullable
    static String describe() {
        Map<String, Integer> counts = new HashMap<>();

        synchronized (sPlaces) {
            prune(nowMs());

            for (Place place : sPlaces) {
                Integer count = counts.get(place.name);
                counts.put(place.name, count != null ? count + 1 : 1);
            }
        }

        if (counts.isEmpty()) {
            return null;
        }

        List<Map.Entry<String, Integer>> places = new ArrayList<>(counts.entrySet());
        Collections.sort(places, (a, b) -> b.getValue() - a.getValue());
        StringBuilder result = new StringBuilder();

        for (int i = 0; i < places.size() && i < MAX_DESCRIBED; i++) {
            result.append(i > 0 ? ", " : "").append(places.get(i).getValue()).append(' ').append(places.get(i).getKey());
        }

        if (places.size() > MAX_DESCRIBED) {
            result.append(", ").append(places.size() - MAX_DESCRIBED).append(" more places");
        }

        return result.toString();
    }

    private static void prune(long nowMs) {
        while (!sPlaces.isEmpty() && nowMs - sPlaces.peekFirst().atMs > WINDOW_MS) {
            sPlaces.removeFirst();
        }
    }

    /**
     * The app's first frame, not of these helpers: who subscribed
     */
    private static String findPlace(StackTraceElement[] stack) {
        for (StackTraceElement frame : stack) {
            String className = frame.getClassName();

            if (className.startsWith(APP_PREFIX) && !className.startsWith(RX_PREFIX)) {
                return className.substring(className.lastIndexOf('.') + 1) + "." + frame.getMethodName();
            }
        }

        return "unknown";
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000;
    }
}
