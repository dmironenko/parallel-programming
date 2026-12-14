package lab3;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.RecursiveTask;
import java.util.concurrent.atomic.AtomicInteger;

final class SearchEngine implements AutoCloseable {
    private static final int MAX_FLIGHTS = 3;

    record Query(int from, int to, int day) {}

    static final class Result {
        record Route(int price, int duration, int[] flights) {
            @Override
            public int[] flights() {
                return flights.clone();
            }

            int compare(int price, int duration, int[] flights, int count) {
                int result = Integer.compare(this.price, price);

                if (result == 0) {
                    result = Integer.compare(this.duration, duration);
                }

                for (int i = 0; result == 0 && i < Math.min(this.flights.length, count); i++) {
                    result = Integer.compare(this.flights[i], flights[i]);
                }

                if (result == 0) {
                    result = Integer.compare(this.flights.length, count);
                }

                return result;
            }

            String flightIds() {
                StringBuilder result = new StringBuilder();
                for (int flight : flights) {
                    if (!result.isEmpty()) {
                        result.append('-');
                    }

                    result.append(flight);
                }

                return result.toString();
            }
        }

        private long routeCount;
        private final Route[] topRoutes = new Route[10];
        private int size;

        long routeCount() {
            return routeCount;
        }

        List<Route> topRoutes() {
            return List.of(Arrays.copyOf(topRoutes, size));
        }

        int worstPrice() {
            return size == topRoutes.length ? topRoutes[size - 1].price() : Integer.MAX_VALUE;
        }

        void offer(int price, int duration, int[] flights, int count) {
            if (size == topRoutes.length
                    && topRoutes[size - 1].compare(price, duration, flights, count) <= 0) {
                return;
            }

            int position = size;
            while (position > 0 && topRoutes[position - 1].compare(price, duration, flights, count) > 0) {
                position--;
            }

            if (size < topRoutes.length) {
                size++;
            }

            for (int i = size - 1; i > position; i--) {
                topRoutes[i] = topRoutes[i - 1];
            }

            topRoutes[position] = new Route(price, duration, Arrays.copyOf(flights, count));
        }

        Result merge(Result other) {
            routeCount += other.routeCount;

            for (int i = 0; i < other.size; i++) {
                Route route = other.topRoutes[i];
                offer(route.price(), route.duration(), route.flights, route.flights.length);
            }

            return this;
        }
    }

    private final ScheduleIndex index;

    private final String mode;
    private final int threadCount;
    private final int threshold;

    private final ExecutorService executor;
    private final ForkJoinPool pool;

    private Map<String, Long> threadTimes;
    private AtomicInteger maxPrice;

    SearchEngine(ScheduleIndex index, String mode, int threadCount, int threshold) {
        if (!mode.equals("seq") && !mode.equals("static") && !mode.equals("forkjoin")) {
            throw new IllegalArgumentException("mode must be seq, static or forkjoin");
        }

        if (threadCount < 1 || threshold < 1) {
            throw new IllegalArgumentException("threads and threshold must be positive");
        }

        this.index = index;
        this.mode = mode;
        this.threadCount = threadCount;
        this.threshold = threshold;
        executor = mode.equals("static") ? Executors.newFixedThreadPool(threadCount) : null;
        pool = mode.equals("forkjoin") ? new ForkJoinPool(threadCount) : null;
    }

    Result search(Query query, boolean statistics) throws InterruptedException, ExecutionException {
        threadTimes = statistics ? new ConcurrentHashMap<>() : null;
        maxPrice = new AtomicInteger(Integer.MAX_VALUE);

        int start = index.firstAirportFlightPositionAtOrAfter(query.from(), query.day() * 1440);
        int end = index.firstAirportFlightPositionAtOrAfter(query.from(), (query.day() + 1) * 1440);
        if (query.from() == query.to() || start == end) {
            return new Result();
        }

        if (mode.equals("seq")) {
            return searchRange(query, start, end, new int[MAX_FLIGHTS], 0, 0, 0);
        }

        if (mode.equals("forkjoin")) {
            return pool.invoke(new SearchTask(query, start, end, new int[MAX_FLIGHTS], 0, 0, 0));
        }

        List<Callable<Result>> tasks = new ArrayList<>();
        for (int i = 0; i < threadCount; i++) {
            int low = start + (int) ((long) (end - start) * i / threadCount);
            int high = start + (int) ((long) (end - start) * (i + 1) / threadCount);

            tasks.add(() -> searchRange(query, low, high, new int[MAX_FLIGHTS], 0, 0, 0));
        }

        Result result = new Result();
        for (Future<Result> task : executor.invokeAll(tasks)) {
            result.merge(task.get());
        }

        return result;
    }

    Map<String, Long> threadTimes() {
        return threadTimes;
    }

    private Result searchRange(Query query, int start, int end, int[] flights, int count, int departure, int price) {
        long startTime = threadTimes == null ? 0 : System.nanoTime();
        Result result = new Result();
        searchRoutes(query, start, end, flights, count, departure, price, result);
        recordTime(startTime);
        publishPrice(result);

        return result;
    }

    private void searchRoutes(Query query, int start, int end, int[] flights, int count, int departure, int price, Result result) {
        for (int position = start; position < end; position++) {
            int flight = index.airportFlightId(position);
            int destination = index.destination(flight);
            boolean visited = destination == query.from();

            for (int i = 0; i < count; i++) {
                if (destination == index.destination(flights[i])) {
                    visited = true;
                    break;
                }
            }

            if (visited) {
                continue;
            }

            flights[count] = flight;
            int firstDeparture = count == 0 ? index.departureTime(flight) : departure;
            int totalPrice = price + index.price(flight);

            if (destination == query.to()) {
                result.routeCount++;
                result.offer(totalPrice, index.arrivalTime(flight) - firstDeparture, flights, count + 1);
            } else if (count + 1 == flights.length - 1) {
                int low = index.firstRouteFlightPositionAtOrAfter(destination, query.to(), index.arrivalTime(flight) + 60);
                int high = index.firstRouteFlightPositionAtOrAfter(destination, query.to(), index.arrivalTime(flight) + 361);
                result.routeCount += high - low;

                if (totalPrice <= Math.min(result.worstPrice(), maxPrice.get())) {
                    for (int i = low; i < high; i++) {
                        int lastFlight = index.routeFlightId(i);
                        flights[count + 1] = lastFlight;
                        result.offer(totalPrice + index.price(lastFlight), index.arrivalTime(lastFlight) - firstDeparture, flights, count + 2);
                    }
                }
            } else if (count + 1 < flights.length) {
                int low = index.firstAirportFlightPositionAtOrAfter(destination, index.arrivalTime(flight) + 60);
                int high = index.firstAirportFlightPositionAtOrAfter(destination, index.arrivalTime(flight) + 361);
                searchRoutes(query, low, high, flights, count + 1, firstDeparture, totalPrice, result);
            }
        }

        publishPrice(result);
    }

    private void publishPrice(Result result) {
        int price = result.worstPrice();
        if (price < maxPrice.get()) {
            maxPrice.accumulateAndGet(price, Math::min);
        }
    }

    private void recordTime(long startTime) {
        if (threadTimes == null) {
            return;
        }

        long elapsed = System.nanoTime() - startTime;
        threadTimes.merge(Thread.currentThread().getName(), elapsed, Long::sum);
    }

    private final class SearchTask extends RecursiveTask<Result> {
        private final Query query;

        private final int start;
        private final int end;

        private final int[] flights;
        private final int count;
        private final int departure;
        private final int price;

        SearchTask(Query query, int start, int end, int[] flights, int count, int departure, int price) {
            this.query = query;
            this.start = start;
            this.end = end;
            this.flights = flights;
            this.count = count;
            this.departure = departure;
            this.price = price;
        }

        @Override
        protected Result compute() {
            if (end - start > threshold) {
                int middle = start + (end - start) / 2;
                SearchTask left = new SearchTask(query, start, middle, flights.clone(), count, departure, price);
                left.fork();
                Result right = new SearchTask(query, middle, end, flights, count, departure, price).compute();

                return left.join().merge(right);
            }

            if (end - start != 1) {
                return searchRange(query, start, end, flights, count, departure, price);
            }

            int flight = index.airportFlightId(start);
            int destination = index.destination(flight);
            boolean visited = destination == query.from();
            for (int i = 0; i < count; i++) {
                if (destination == index.destination(flights[i])) {
                    visited = true;
                    break;
                }
            }

            if (visited || destination == query.to() || count + 1 >= flights.length - 1) {
                return searchRange(query, start, end, flights, count, departure, price);
            }

            int low = index.firstAirportFlightPositionAtOrAfter(destination, index.arrivalTime(flight) + 60);
            int high = index.firstAirportFlightPositionAtOrAfter(destination, index.arrivalTime(flight) + 361);

            if (high - low <= threshold) {
                return searchRange(query, start, end, flights, count, departure, price);
            }

            flights[count] = flight;
            int firstDeparture = count == 0 ? index.departureTime(flight) : departure;

            return new SearchTask(query, low, high, flights, count + 1, firstDeparture, price + index.price(flight)).compute();
        }
    }

    @Override
    public void close() {
        if (executor != null) {
            executor.close();
        }

        if (pool != null) {
            pool.close();
        }
    }
}
