package lab3;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

public class StudentAggregator implements Aggregator {
    private static final String POOL_OPTION = "pool";
    private static final int DEFAULT_POOL_SIZE = 200;

    private static final long MARGIN_NANOS = TimeUnit.MILLISECONDS.toNanos(40);

    private final Kit kit;

    private final ExecutorService executor;
    private final ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1);

    private final Map<String, Semaphore> airlineSemaphores = new HashMap<>();
    private final Set<AggregatorTask> searches = ConcurrentHashMap.newKeySet();

    private final LongAdder callCount = new LongAdder();
    private final LongAdder requestTimeNanos = new LongAdder();
    private final LongAdder semaphoreWaitNanos = new LongAdder();
    private final LongAdder queueWaitNanos = new LongAdder();
    private final LongAdder taskCount = new LongAdder();
    private final LongAdder rejectedCount = new LongAdder();

    public StudentAggregator(Kit kit) {
        this(kit, createPool(kit));
    }

    protected StudentAggregator(Kit kit, ExecutorService executor) {
        this.kit = kit;
        this.executor = executor;

        for (String airline : kit.limits().keySet()) {
            airlineSemaphores.put(airline, new Semaphore(kit.limit(airline)));
        }

        scheduler.setRemoveOnCancelPolicy(true);
    }

    private static ExecutorService createPool(Kit kit) {
        int threadCount = kit.intOption(POOL_OPTION, DEFAULT_POOL_SIZE);

        return new ThreadPoolExecutor(threadCount, threadCount, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(threadCount));
    }

    @Override
    public CompletableFuture<Answer> search(Search search) {
        AggregatorTask task = new AggregatorTask(search);
        searches.add(task);
        task.start();

        return task.future;
    }

    private final class AggregatorTask {
        private final Search search;

        private final Map<PriceKey, PriceResult> priceResults = new LinkedHashMap<>();
        private final Queue<Map.Entry<PriceKey, PriceResult>> results = new ConcurrentLinkedQueue<>();
        private final Map<PriceKey, PriceCall> activeCalls = new HashMap<>();
        private final List<Runnable> tasks = new ArrayList<>();
        private final CompletableFuture<Answer> future = new CompletableFuture<>();

        private final long startTime = System.nanoTime();
        private final long requestDeadline;

        private final AtomicInteger completedTasks = new AtomicInteger();

        private ScheduledFuture<?> timeoutTask;
        private boolean stopping;
        private boolean completed;
        private RuntimeException failure;

        AggregatorTask(Search search) {
            this.search = search;
            requestDeadline = search.deadlineNanos() - MARGIN_NANOS;

            for (Search.Route route : search.routes()) {
                for (Flight flight : route.flights()) {
                    priceResults.put(flight.priceKey(), null);
                }
            }

            for (PriceKey key : priceResults.keySet()) {
                tasks.add(() -> runRequest(key));
            }
        }

        void start() {
            timeoutTask = scheduler.schedule(this::stop, Math.max(0, remainingTimeNanos()), TimeUnit.NANOSECONDS);
            for (Runnable task : tasks) {
                boolean allFinished = false;
                synchronized (this) {
                    if (stopping) {
                        break;
                    }

                    try {
                        executor.execute(task);
                    } catch (RejectedExecutionException e) {
                        rejectedCount.increment();
                        allFinished = completedTasks.incrementAndGet() == tasks.size();
                    }
                }

                if (allFinished) {
                    stop();
                }
            }
        }

        private long remainingTimeNanos() {
            return requestDeadline - System.nanoTime();
        }

        private void runRequest(PriceKey key) {
            synchronized (this) {
                if (stopping) {
                    return;
                }
            }

            queueWaitNanos.add(System.nanoTime() - startTime);
            taskCount.increment();

            Semaphore semaphore = airlineSemaphores.get(key.airline());
            boolean permitAcquired = false;
            boolean requestFailed = false;

            try {
                long waitStartTime = System.nanoTime();
                permitAcquired = semaphore.tryAcquire(Math.max(0, remainingTimeNanos()), TimeUnit.NANOSECONDS);
                semaphoreWaitNanos.add(System.nanoTime() - waitStartTime);

                if (permitAcquired) {
                    while (!Thread.currentThread().isInterrupted() && remainingTimeNanos() > 0) {
                        PriceResult priceResult = getPrice(key);

                        if (priceResult.kind() != PriceResult.Kind.ERR) {
                            break;
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                synchronized (this) {
                    failure = e;
                }

                requestFailed = true;
            } finally {
                if (permitAcquired) {
                    semaphore.release();
                }

                if (completedTasks.incrementAndGet() == tasks.size() || requestFailed) {
                    stop();
                }
            }
        }

        private PriceResult getPrice(PriceKey key) throws InterruptedException {
            PriceCall call;
            long requestStartTime;
            synchronized (this) {
                if (stopping || remainingTimeNanos() <= 0) {
                    return PriceResult.TIMEOUT;
                }

                requestStartTime = System.nanoTime();
                call = kit.client().getAsync(key, search.id());
                activeCalls.put(key, call);
            }

            PriceResult priceResult = PriceResult.TIMEOUT;
            try {
                priceResult = call.future().get();
            } catch (CancellationException e) {
            } catch (ExecutionException e) {
                throw new IllegalStateException(e.getCause());
            } finally {
                callCount.increment();
                requestTimeNanos.add(System.nanoTime() - requestStartTime);

                if (priceResult.ok()) {
                    results.add(Map.entry(key, priceResult));
                }

                synchronized (this) {
                    activeCalls.remove(key);
                }
            }

            return priceResult;
        }

        private void stop() {
            boolean allFinished;
            synchronized (this) {
                if (stopping) {
                    return;
                }

                stopping = true;
                allFinished = completedTasks.get() == tasks.size();
            }

            if (executor instanceof ThreadPoolExecutor threadPool) {
                for (Runnable task : tasks) {
                    threadPool.remove(task);
                }
            }

            if (timeoutTask != null) {
                timeoutTask.cancel(false);
            }

            if (allFinished) {
                complete();
            } else {
                synchronized (this) {
                    if (!completed) {
                        timeoutTask = scheduler.schedule(this::complete, MARGIN_NANOS / 4, TimeUnit.NANOSECONDS);
                    }
                }
            }
        }

        private void complete() {
            Map<PriceKey, PriceCall> pendingCalls;
            synchronized (this) {
                if (completed) {
                    return;
                }

                completed = true;
                pendingCalls = new HashMap<>(activeCalls);
            }

            for (Map.Entry<PriceKey, PriceCall> entry : pendingCalls.entrySet()) {
                PriceCall call = entry.getValue();
                if (!call.cancel()) {
                    PriceResult priceResult = call.future().join();
                    if (priceResult.ok()) {
                        priceResults.put(entry.getKey(), priceResult);
                    }
                }
            }

            Map.Entry<PriceKey, PriceResult> result;
            while ((result = results.poll()) != null) {
                priceResults.put(result.getKey(), result.getValue());
            }

            if (timeoutTask != null) {
                timeoutTask.cancel(false);
            }

            searches.remove(this);

            if (failure != null) {
                future.completeExceptionally(failure);
            } else {
                future.complete(buildAnswer());
            }
        }

        private Answer buildAnswer() {
            List<Answer.RouteResult> routes = new ArrayList<>();
            for (Search.Route route : search.routes()) {
                boolean missing = false;
                boolean noSeats = false;
                int totalPrice = 0;

                for (Flight flight : route.flights()) {
                    PriceResult priceResult = priceResults.get(flight.priceKey());
                    if (priceResult == null) {
                        missing = true;
                        continue;
                    }

                    int price = priceResult.priceOf(flight.id());
                    if (price < 0) {
                        noSeats = true;
                    } else {
                        totalPrice += price;
                    }
                }

                if (noSeats) {
                    routes.add(Answer.RouteResult.NO_SEATS);
                } else if (missing) {
                    routes.add(Answer.RouteResult.UNPRICED);
                } else {
                    routes.add(Answer.RouteResult.priced(totalPrice));
                }
            }

            return Answer.of(search, routes);
        }
    }

    @Override
    public void close() throws InterruptedException {
        for (AggregatorTask search : searches) {
            search.stop();
            search.complete();
        }

        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("price workers did not stop");
            }
        } finally {
            scheduler.shutdown();
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
                throw new IllegalStateException("price timer did not stop");
            }
        }

        double executedTaskCount = Math.max(1, taskCount.sum());
        System.err.printf(Locale.ROOT,
                "METRICS calls=%d meanGetMs=%.3f meanSlotMs=%.3f meanQueueMs=%.3f rejected=%d%n",
                callCount.sum(), requestTimeNanos.sum() / Math.max(1.0, callCount.sum()) / 1e6,
                semaphoreWaitNanos.sum() / executedTaskCount / 1e6, queueWaitNanos.sum() / executedTaskCount / 1e6, rejectedCount.sum());
    }
}
