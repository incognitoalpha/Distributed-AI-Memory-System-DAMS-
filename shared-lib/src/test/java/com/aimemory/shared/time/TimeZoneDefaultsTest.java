package com.aimemory.shared.time;

import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.util.TimeZone;

import static org.junit.jupiter.api.Assertions.assertEquals;

class TimeZoneDefaultsTest {

    @Test
    void useUtc_sets_jvm_default_time_zone_to_utc() {
        TimeZone original = TimeZone.getDefault();
        try {
            TimeZoneDefaults.useUtc();
            assertEquals(ZoneOffset.UTC, TimeZone.getDefault().toZoneId().getRules().getOffset(java.time.Instant.now()));
            assertEquals("UTC", TimeZone.getDefault().getID());
        } finally {
            TimeZone.setDefault(original);
        }
    }
}
