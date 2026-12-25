package com.aimemory.shared.time;

import java.util.TimeZone;

/**
 * Ensures services connect to PostgreSQL using a canonical UTC time zone.
 *
 * <p>All persistence timestamps use UTC. Some hosts (for example Windows machines using
 * legacy JVM zone IDs such as {@code Asia/Calcutta}) send a time-zone identifier that
 * PostgreSQL rejects during connection startup. Setting the JVM default to UTC before
 * Spring initializes the datasource keeps local runs portable.</p>
 *
 * @author agent
 * @since 1.0.0
 */
public final class TimeZoneDefaults {

    private TimeZoneDefaults() {
    }

    public static void useUtc() {
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
    }
}
