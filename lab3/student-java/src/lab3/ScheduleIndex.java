package lab3;

import java.util.Arrays;

final class ScheduleIndex {
    private final Schedule schedule;

    private final int[] arrivalTimes;
    private final int[] destinations;
    private final int[] prices;

    private final Integer[] flightsByAirport;
    private final Integer[] flightsByRoute;

    private final int[] airportOffsets;
    private final int[] routeOffsets;

    ScheduleIndex(Schedule schedule) {
        this.schedule = schedule;
        int flightCount = schedule.nFlights;
        int airportCount = schedule.nAirports;

        arrivalTimes = new int[flightCount];
        destinations = new int[flightCount];
        prices = new int[flightCount];

        flightsByAirport = new Integer[flightCount];
        flightsByRoute = new Integer[flightCount];

        airportOffsets = new int[airportCount + 1];
        routeOffsets = new int[airportCount * airportCount + 1];

        for (int id = 0; id < flightCount; id++) {
            int from = schedule.from(id);
            int to = schedule.to(id);

            arrivalTimes[id] = schedule.arr(id);
            destinations[id] = to;
            prices[id] = schedule.price(id);

            airportOffsets[from + 1]++;
            routeOffsets[from * airportCount + to + 1]++;
        }

        for (int i = 1; i < airportOffsets.length; i++) {
            airportOffsets[i] += airportOffsets[i - 1];
        }

        for (int i = 1; i < routeOffsets.length; i++) {
            routeOffsets[i] += routeOffsets[i - 1];
        }

        int[] airportPositions = airportOffsets.clone();
        int[] routePositions = routeOffsets.clone();
        for (int id = 0; id < flightCount; id++) {
            int from = schedule.from(id);
            int routeIndex = from * airportCount + destinations[id];
            flightsByAirport[airportPositions[from]++] = id;
            flightsByRoute[routePositions[routeIndex]++] = id;
        }

        for (int i = 0; i < airportCount; i++) {
            Arrays.sort(flightsByAirport, airportOffsets[i], airportOffsets[i + 1], (a, b) -> Integer.compare(schedule.dep(a), schedule.dep(b)));
        }

        for (int i = 0; i + 1 < routeOffsets.length; i++) {
            Arrays.sort(flightsByRoute, routeOffsets[i], routeOffsets[i + 1], (a, b) -> Integer.compare(schedule.dep(a), schedule.dep(b)));
        }
    }

    int departureTime(int flightId) {
        return schedule.dep(flightId);
    }

    int arrivalTime(int flightId) {
        return arrivalTimes[flightId];
    }

    int destination(int flightId) {
        return destinations[flightId];
    }

    int price(int flightId) {
        return prices[flightId];
    }

    int airportFlightId(int position) {
        return flightsByAirport[position];
    }

    int firstAirportFlightPositionAtOrAfter(int airport, int departure) {
        return lowerBound(flightsByAirport, airportOffsets[airport], airportOffsets[airport + 1], departure);
    }

    int firstRouteFlightPositionAtOrAfter(int from, int to, int departure) {
        int routeIndex = from * schedule.nAirports + to;

        return lowerBound(flightsByRoute, routeOffsets[routeIndex], routeOffsets[routeIndex + 1], departure);
    }

    int routeFlightId(int position) {
        return flightsByRoute[position];
    }

    private int lowerBound(Integer[] entries, int low, int high, int departure) {
        while (low < high) {
            int middle = low + (high - low) / 2;
            if (schedule.dep(entries[middle]) < departure) {
                low = middle + 1;
            } else {
                high = middle;
            }
        }

        return low;
    }
}
