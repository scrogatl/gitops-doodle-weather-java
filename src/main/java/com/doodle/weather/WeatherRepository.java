package com.doodle.weather;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/** Same queries as the .NET weather service, so both show up side by side in the database view. */
@Repository
public class WeatherRepository {

    public record Station(int id, String code, String city) {}
    public record Observation(LocalDateTime observedAt, BigDecimal temperatureC, String summary) {}
    public record HighLow(BigDecimal lowC, BigDecimal highC) {}

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    public WeatherRepository(JdbcTemplate jdbc, PlatformTransactionManager txManager) {
        this.jdbc = jdbc;
        this.tx = new TransactionTemplate(txManager);
    }

    /** ORDER BY RAND() on purpose: a classic query-analysis talking point. */
    public Station randomStation() {
        return jdbc.queryForObject(
                "SELECT id, code, city FROM stations ORDER BY RAND() LIMIT 1",
                (rs, i) -> new Station(rs.getInt(1), rs.getString(2), rs.getString(3)));
    }

    public Station stationByCode(String code) {
        return jdbc.queryForObject(
                "SELECT id, code, city FROM stations WHERE code = ?",
                (rs, i) -> new Station(rs.getInt(1), rs.getString(2), rs.getString(3)), code);
    }

    public Observation latestObservation(int stationId) {
        return jdbc.queryForObject(
                "SELECT observed_at, temperature_c, summary FROM observations "
                        + "WHERE station_id = ? ORDER BY observed_at DESC LIMIT 1",
                (rs, i) -> new Observation(rs.getObject(1, LocalDateTime.class), rs.getBigDecimal(2), rs.getString(3)),
                stationId);
    }

    public HighLow highLow24h(int stationId, LocalDateTime observedAt) {
        return jdbc.queryForObject(
                "SELECT MIN(temperature_c), MAX(temperature_c) FROM observations "
                        + "WHERE station_id = ? AND observed_at > TIMESTAMPADD(HOUR, -24, ?)",
                (rs, i) -> new HighLow(rs.getBigDecimal(1), rs.getBigDecimal(2)),
                stationId, observedAt);
    }

    /** Deliberately slow: correlated subquery over the unindexed summary column. */
    public long anomalyScan(int stationId) {
        Long n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM observations o1 "
                        + "WHERE o1.station_id = ? "
                        + "AND o1.temperature_c > (SELECT AVG(o2.temperature_c) + 5 FROM observations o2 WHERE o2.summary = o1.summary)",
                Long.class, stationId);
        return n == null ? 0 : n;
    }

    /**
     * Simulates a reporting job holding locks: locks the last hour of forecast_requests, including the gap
     * after the newest row under REPEATABLE READ, so every request's recordRequest INSERT waits until commit.
     */
    public long lockRecentRequests(int holdSeconds) {
        Long n = tx.execute(status -> {
            Long count = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM forecast_requests WHERE requested_at >= NOW(3) - INTERVAL 1 HOUR FOR UPDATE",
                    Long.class);
            jdbc.queryForObject("SELECT SLEEP(?)", Integer.class, holdSeconds);
            return count;
        });
        return n == null ? 0 : n;
    }

    public void recordRequest(String shard, int stationId, int temperatureC, String summary) {
        jdbc.update(
                "INSERT INTO forecast_requests (service, shard, station_id, temperature_c, summary) VALUES (?, ?, ?, ?, ?)",
                "weather-java", shard, stationId, temperatureC, summary);
    }
}
