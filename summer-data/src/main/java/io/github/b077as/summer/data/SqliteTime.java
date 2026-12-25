package io.github.b077as.summer.data;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/** SQLite keeps times as text. A fixed width keeps the order of the text the order of the times. */
final class SqliteTime {
    static final DateTimeFormatter LOCAL = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS");
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss.SSSSSS");

    private SqliteTime() { }

    static String instant(OffsetDateTime value) { return LOCAL.format(value.withOffsetSameInstant(ZoneOffset.UTC)) + "Z"; }
}
