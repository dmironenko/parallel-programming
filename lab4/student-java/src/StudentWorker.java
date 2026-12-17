import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

final class StudentWorker {
    private static final int BATCH_SIZE = 256;
    private static final int WAIT_MILLIS = 5;

    record Order(String id, String category, long amount, boolean paid) {
        String brokerKey() {
            return URLEncoder.encode(id, StandardCharsets.UTF_8);
        }
    }

    static int partition(String category, int partitions) {
        return Math.floorMod(category.hashCode(), partitions);
    }

    static Optional<Order> parseOrder(String row) {
        String[] fields = row.split(",", -1);
        if (fields.length != 4 || fields[0].isBlank() || fields[1].isBlank()) {
            return Optional.empty();
        }

        String status = fields[3];
        boolean paid = status.equals("PAID");
        if (!paid && !status.equals("PENDING") && !status.equals("CANCELLED")) {
            return Optional.empty();
        }

        String amount = fields[2];
        if (!hasOnlyDigits(amount)) {
            return Optional.empty();
        }

        try {
            return Optional.of(new Order(fields[0], fields[1], Long.parseLong(amount), paid));
        } catch (NumberFormatException invalidAmount) {
            return Optional.empty();
        }
    }

    private static boolean hasOnlyDigits(String value) {
        for (int i = 0; i < value.length(); i++) {
            char digit = value.charAt(i);
            if (digit < '0' || digit > '9') {
                return false;
            }
        }

        return !value.isEmpty();
    }

    static void map(Broker.Chunk chunk, int partitions, int level, Broker broker) throws IOException {
        Map<String, Long> totals = new HashMap<>();
        for (String row : chunk.rows()) {
            Optional<Order> parsed = parseOrder(row);
            if (parsed.isEmpty()) {
                broker.dlq(row);
                continue;
            }

            Order order = parsed.get();
            if (!order.paid()) {
                continue;
            }

            String category = order.category();
            if (level == 1) {
                broker.append(partition(category, partitions), order.brokerKey(), category, order.amount());
            } else {
                totals.merge(category, order.amount(), Math::addExact);
            }
        }

        for (var entry : totals.entrySet()) {
            String category = entry.getKey();
            String key = chunk.id() + ":" + category;
            broker.append(partition(category, partitions), key, category, entry.getValue());
        }
        broker.ack(chunk.tag());
    }

    static void reduce(int partition, int level, Broker broker) throws IOException, InterruptedException {
        Map<String, Long> totals = new HashMap<>();
        Set<String> seenKeys = new HashSet<>();
        int offset = broker.offset(partition);

        while (true) {
            Broker.Batch batch = broker.read(partition, offset, BATCH_SIZE);
            if (batch.state() == Broker.State.EOF) {
                break;
            }
            if (batch.state() == Broker.State.WAIT) {
                Thread.sleep(WAIT_MILLIS);
                continue;
            }

            for (Broker.Record record : batch.records()) {
                offset = record.offset() + 1;
                if (level == 4 && !seenKeys.add(record.key())) {
                    continue;
                }
                totals.merge(record.category(), record.value(), Math::addExact);
            }
            broker.commit(partition, offset);
        }

        for (var entry : totals.entrySet()) {
            if (entry.getValue() != 0) {
                broker.result(partition, entry.getKey(), entry.getValue());
            }
        }
    }
}
