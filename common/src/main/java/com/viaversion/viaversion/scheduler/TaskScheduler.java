/*
 * This file is part of ViaVersion - https://github.com/ViaVersion/ViaVersion
 * Copyright (C) 2016-2026 ViaVersion and contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package com.viaversion.viaversion.scheduler;

import com.google.common.util.concurrent.ThreadFactoryBuilder;
import com.viaversion.viaversion.api.scheduler.Scheduler;
import com.viaversion.viaversion.api.scheduler.Task;
import com.viaversion.viaversion.api.scheduler.TaskStatus;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * LMili adaptation: when LMili's unified scheduler is available, async and
 * delayed work is delegated to it via reflection against the lmili-api
 * entry point {@code fun.bm.mili.api.Mili} ({@code isSupported()} /
 * {@code scheduler()}, with {@code runAsync(Runnable)} and
 * {@code runDelayed(Runnable, long, TimeUnit)} on the scheduler), so no
 * compile-time dependency on lmili-api is introduced and no thread pool is
 * created on LMili. The fallback pools below are created lazily and only
 * when LMili is absent or unsupported, preserving the original upstream
 * behaviour on every other platform.
 */
public final class TaskScheduler implements Scheduler {

    private static final LmiliApi LMILI = LmiliApi.resolve();

    private final Set<LmiliTask> lmiliTasks = ConcurrentHashMap.newKeySet();
    private volatile ExecutorService executorService;
    private volatile ScheduledExecutorService scheduledExecutorService;
    private volatile boolean shutdown;

    @Override
    public Task execute(final Runnable runnable) {
        final Object scheduler = lmiliScheduler();
        if (scheduler != null) {
            final LmiliTask task = new LmiliTask(runnable, 0, null);
            lmiliTasks.add(task);
            try {
                LMILI.runAsync(scheduler, task);
            } catch (final RuntimeException e) {
                lmiliTasks.remove(task);
                throw e;
            }
            return task;
        }
        return new SubmittedTask(executor().submit(runnable));
    }

    @Override
    public Task schedule(final Runnable runnable, final long delay, final TimeUnit timeUnit) {
        final Object scheduler = lmiliScheduler();
        if (scheduler != null) {
            final LmiliTask task = new LmiliTask(runnable, 0, null);
            lmiliTasks.add(task);
            try {
                // LMili rejects negative delays; upstream semantics treat them as immediate.
                LMILI.runDelayed(scheduler, task, Math.max(0, delay), timeUnit);
            } catch (final RuntimeException e) {
                lmiliTasks.remove(task);
                throw e;
            }
            return task;
        }
        return new ScheduledTask(scheduledExecutor().schedule(runnable, delay, timeUnit));
    }

    @Override
    public Task scheduleRepeating(final Runnable runnable, final long delay, final long period, final TimeUnit timeUnit) {
        if (period <= 0) {
            throw new IllegalArgumentException("period must be positive");
        }
        final Object scheduler = lmiliScheduler();
        if (scheduler != null) {
            // lmili-api has no repeating primitive: chain runDelayed calls.
            final LmiliTask task = new LmiliTask(runnable, period, timeUnit);
            lmiliTasks.add(task);
            try {
                LMILI.runDelayed(scheduler, task, Math.max(0, delay), timeUnit);
            } catch (final RuntimeException e) {
                lmiliTasks.remove(task);
                throw e;
            }
            return task;
        }
        return new ScheduledTask(scheduledExecutor().scheduleAtFixedRate(runnable, delay, period, timeUnit));
    }

    @Override
    public void shutdown() {
        final ExecutorService executor;
        final ScheduledExecutorService scheduled;
        synchronized (this) {
            shutdown = true;
            executor = executorService;
            scheduled = scheduledExecutorService;
        }
        for (final LmiliTask task : lmiliTasks) {
            task.cancel();
        }
        lmiliTasks.clear();
        if (executor != null) {
            executor.shutdown();
        }
        if (scheduled != null) {
            scheduled.shutdown();
        }
        try {
            if (executor != null) {
                executor.awaitTermination(1, TimeUnit.SECONDS);
            }
            if (scheduled != null) {
                scheduled.awaitTermination(1, TimeUnit.SECONDS);
            }
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            e.printStackTrace();
        }
    }

    /**
     * Returns the LMili scheduler if lmili-api is present and supported, or
     * {@code null} to fall back to the upstream pools. {@code isSupported()}
     * must be checked first: when unsupported, {@code Mili.scheduler()}
     * returns a no-op scheduler that silently drops tasks. The check runs
     * per submission so a scheduler registered after this instance was
     * created is still picked up, and no pool is created in the meantime.
     */
    private Object lmiliScheduler() {
        if (shutdown) {
            throw new RejectedExecutionException("TaskScheduler is shut down");
        }
        return LMILI != null ? LMILI.schedulerIfSupported() : null;
    }

    private ExecutorService executor() {
        ExecutorService executor = executorService;
        if (executor == null) {
            synchronized (this) {
                if (shutdown) {
                    throw new RejectedExecutionException("TaskScheduler is shut down");
                }
                executor = executorService;
                if (executor == null) {
                    executor = Executors.newCachedThreadPool(new ThreadFactoryBuilder().setNameFormat("Via Async Task %d").build());
                    executorService = executor;
                }
            }
        }
        return executor;
    }

    private ScheduledExecutorService scheduledExecutor() {
        ScheduledExecutorService scheduled = scheduledExecutorService;
        if (scheduled == null) {
            synchronized (this) {
                if (shutdown) {
                    throw new RejectedExecutionException("TaskScheduler is shut down");
                }
                scheduled = scheduledExecutorService;
                if (scheduled == null) {
                    scheduled = Executors.newScheduledThreadPool(
                        1, // Fix for https://bugs.openjdk.java.net/browse/JDK-8129861
                        new ThreadFactoryBuilder().setNameFormat("Via Async Scheduler %d").build()
                    );
                    scheduledExecutorService = scheduled;
                }
            }
        }
        return scheduled;
    }

    /** Reflective handle on {@code fun.bm.mili.api.Mili} and its scheduler. */
    private static final class LmiliApi {

        private final Method isSupported;
        private final Method scheduler;
        private final Method runAsync;
        private final Method runDelayed;

        private LmiliApi(final Method isSupported, final Method scheduler, final Method runAsync, final Method runDelayed) {
            this.isSupported = isSupported;
            this.scheduler = scheduler;
            this.runAsync = runAsync;
            this.runDelayed = runDelayed;
        }

        private static LmiliApi resolve() {
            final ClassLoader[] loaders = {
                TaskScheduler.class.getClassLoader(),
                Thread.currentThread().getContextClassLoader()
            };
            for (final ClassLoader loader : loaders) {
                if (loader == null) {
                    continue;
                }
                try {
                    final Class<?> mili = Class.forName("fun.bm.mili.api.Mili", false, loader);
                    final Method isSupported = mili.getMethod("isSupported");
                    final Method scheduler = mili.getMethod("scheduler");
                    // Resolve against the Scheduler interface, not the impl class.
                    final Class<?> schedulerType = scheduler.getReturnType();
                    final Method runAsync = schedulerType.getMethod("runAsync", Runnable.class);
                    final Method runDelayed = schedulerType.getMethod("runDelayed", Runnable.class, long.class, TimeUnit.class);
                    return new LmiliApi(isSupported, scheduler, runAsync, runDelayed);
                } catch (final ReflectiveOperationException | LinkageError ignored) {
                    // Not on LMili (or an incompatible lmili-api): fall back.
                }
            }
            return null;
        }

        private Object schedulerIfSupported() {
            if (!Boolean.TRUE.equals(invoke(isSupported, null))) {
                return null;
            }
            return invoke(scheduler, null);
        }

        private void runAsync(final Object scheduler, final Runnable runnable) {
            invoke(runAsync, scheduler, runnable);
        }

        private void runDelayed(final Object scheduler, final Runnable runnable, final long delay, final TimeUnit timeUnit) {
            invoke(runDelayed, scheduler, runnable, delay, timeUnit);
        }

        private static Object invoke(final Method method, final Object target, final Object... args) {
            try {
                return method.invoke(target, args);
            } catch (final InvocationTargetException e) {
                final Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (cause instanceof Error error) {
                    throw error;
                }
                throw new RuntimeException(cause);
            } catch (final IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }
    }

    /**
     * Task backed by the LMili scheduler. Cancellation is cooperative: the
     * underlying delayed entry still fires, but the runnable is skipped.
     * A repeating task reschedules itself before each run, approximating
     * the fixed-rate semantics of the upstream scheduled pool.
     */
    private final class LmiliTask implements Task, Runnable {

        private final Runnable runnable;
        private final long period;
        private final TimeUnit timeUnit;
        private final AtomicBoolean cancelled = new AtomicBoolean();
        private volatile boolean running;
        private volatile boolean done;

        private LmiliTask(final Runnable runnable, final long period, final TimeUnit timeUnit) {
            this.runnable = runnable;
            this.period = period;
            this.timeUnit = timeUnit;
        }

        @Override
        public void run() {
            if (cancelled.get() || shutdown) {
                done = true;
                lmiliTasks.remove(this);
                return;
            }
            if (period > 0) {
                final Object scheduler = LMILI != null ? LMILI.schedulerIfSupported() : null;
                if (scheduler == null) {
                    done = true;
                    lmiliTasks.remove(this);
                    return;
                }
                try {
                    LMILI.runDelayed(scheduler, this, period, timeUnit);
                } catch (final RuntimeException e) {
                    cancelled.set(true);
                    done = true;
                    lmiliTasks.remove(this);
                    e.printStackTrace();
                    return;
                }
            }
            running = true;
            try {
                runnable.run();
            } catch (final Throwable t) {
                // Upstream captures task exceptions in the returned Future;
                // keep them from escaping into the LMili scheduler, and stop
                // a repeating task like scheduleAtFixedRate would.
                cancelled.set(true);
                t.printStackTrace();
            } finally {
                running = false;
                if (period <= 0 || cancelled.get()) {
                    done = true;
                    lmiliTasks.remove(this);
                }
            }
        }

        @Override
        public TaskStatus status() {
            if (cancelled.get() || done) {
                return TaskStatus.STOPPED;
            }
            return running ? TaskStatus.RUNNING : TaskStatus.SCHEDULED;
        }

        @Override
        public void cancel() {
            cancelled.set(true);
        }
    }
}
