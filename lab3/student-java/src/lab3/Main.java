package lab3;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Main {
    public static void main(String[] args) throws Exception {
        String mode = "seq";
        int threadCount = Runtime.getRuntime().availableProcessors();
        int threshold = 256;

        int warmupCount = 0;
        int runCount = 1;
        int queryNumber = 0;
        boolean collectStatistics = false;

        Path dataDirectory = Path.of("../data");
        Path queriesFile = null;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--mode" -> mode = args[++i];
                case "--threads" -> threadCount = Integer.parseInt(args[++i]);
                case "--threshold" -> threshold = Integer.parseInt(args[++i]);
                case "--warmup" -> warmupCount = Integer.parseInt(args[++i]);
                case "--runs" -> runCount = Integer.parseInt(args[++i]);
                case "--query" -> queryNumber = Integer.parseInt(args[++i]);
                case "--data" -> dataDirectory = Path.of(args[++i]);
                case "--queries" -> queriesFile = Path.of(args[++i]);
                case "--stats" -> collectStatistics = true;
                default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
            }
        }

        if (queriesFile == null) {
            queriesFile = dataDirectory.resolve("queries.txt");
        }

        List<String> queryLines = Files.readAllLines(queriesFile).stream().filter(line -> !line.isBlank()).toList();

        Schedule schedule = Schedule.open(dataDirectory.resolve("schedule.bin"));
        ScheduleIndex index = new ScheduleIndex(schedule);

        try (SearchEngine search = new SearchEngine(index, mode, threadCount, threshold)) {
            for (int queryId = 1; queryId <= queryLines.size(); queryId++) {
                if (queryNumber != 0 && queryNumber != queryId) {
                    continue;
                }

                String[] queryParts = queryLines.get(queryId - 1).strip().split("\\s+");
                int from = schedule.airportId(queryParts[0]);
                int to = schedule.airportId(queryParts[1]);
                int day = Integer.parseInt(queryParts[2]);

                SearchEngine.Query query = new SearchEngine.Query(from, to, day);
                for (int i = 0; i < warmupCount; i++) {
                    search.search(query, false);
                }

                double[] times = new double[runCount];
                SearchEngine.Result result = null;
                for (int i = 0; i < runCount; i++) {
                    long startTime = System.nanoTime();
                    result = search.search(query, collectStatistics);
                    times[i] = (System.nanoTime() - startTime) / 1e6;
                }

                Arrays.sort(times);
                System.out.printf(Locale.ROOT, "Q%d %s %s %d count=%d ms=%.3f%n",
                        queryId, queryParts[0], queryParts[1], day, result.routeCount(), times[runCount / 2]);

                for (SearchEngine.Result.Route route : result.topRoutes()) {
                    System.out.printf("  %d %d %s%n", route.price(), route.duration(), route.flightIds());
                }

                if (collectStatistics) {
                    for (Map.Entry<String, Long> worker : search.threadTimes().entrySet()) {
                        System.err.printf("WORK %s Q%d %s %d%n", mode, queryId,
                                worker.getKey(), worker.getValue());
                    }
                }
            }
        }
    }
}
