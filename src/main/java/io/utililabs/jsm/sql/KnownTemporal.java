package io.utililabs.jsm.sql;

import java.time.temporal.TemporalAccessor;

/** A closed temporal expression, including an explicitly typed SQL NULL. */
interface KnownTemporal extends TypedValue {
    TemporalAccessor temporal();
    @Override default java.time.LocalTime timeBound(boolean upper) {
        TemporalAccessor value=temporal();
        if (value instanceof java.time.LocalTime) return (java.time.LocalTime)value;
        if (value instanceof java.time.LocalDateTime) return ((java.time.LocalDateTime)value).toLocalTime();
        return null;
    }
    @Override default MetadataInput.CivilRange civilRange() {
        TemporalAccessor value=temporal();
        if (value instanceof java.time.LocalDate) return MetadataInput.CivilRange.point((java.time.LocalDate)value);
        if (value instanceof java.time.LocalDateTime)
            return MetadataInput.CivilRange.point(((java.time.LocalDateTime)value).toLocalDate());
        return null;
    }
    @Override default boolean safeToRepeat() { return true; }
}
