package com.sidis.airportservice.Saga;

import java.time.LocalTime;
import java.time.format.DateTimeParseException;

/** T2b uses the departure airport's local clock. Opening is inclusive and closing is exclusive. */
final class SfoDepartureHours {
    private SfoDepartureHours() {
    }

    static boolean allows(String hours, LocalTime departure) {
        if (hours == null) {
            return false;
        }
        if ("24h".equalsIgnoreCase(hours.trim())) {
            return true;
        }
        String[] limits = hours.trim().split("\\s*-\\s*", -1);
        if (limits.length != 2) {
            return false;
        }
        try {
            LocalTime opening = LocalTime.parse(limits[0]);
            if ("24:00".equals(limits[1])) {
                return !departure.isBefore(opening);
            }
            LocalTime closing = LocalTime.parse(limits[1]);
            if (closing.isBefore(opening)) {
                return !departure.isBefore(opening) || departure.isBefore(closing);
            }
            return !departure.isBefore(opening) && departure.isBefore(closing);
        } catch (DateTimeParseException invalidHours) {
            return false;
        }
    }
}
