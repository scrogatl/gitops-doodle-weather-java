package com.doodle.weather;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

@RestController
public class WeatherController {

    private static final Logger log = LoggerFactory.getLogger(WeatherController.class);

    private static final String[] SUMMARIES = new String[] {
            "Freezing", "Bracing", "Chilly", "Cool", "Mild", "Warm", "Balmy", "Hot", "Sweltering", "Scorching"
    };

    private final Random random = new Random();
    private final Executor forecastExecutor;
    private final Executor radarExecutor;

    private final WeatherRepository repository;

    @Value("${SHARD:na}")
    private String shard;

    // % of requests that also run the deliberately slow "anomaly" query.
    @Value("${SLOW_QUERY_PCT:100}")
    private volatile int slowQueryPct;

    // % of requests that hold a lock on forecast_requests for REPORT_LOCK_SECONDS, blocking other requests' INSERTs.
    @Value("${REPORT_LOCK_PCT:2}")
    private volatile int reportLockPct;

    @Value("${REPORT_LOCK_SECONDS:30}")
    private int reportLockSeconds;

    public WeatherController(
            @Qualifier("forecastExecutor") Executor forecastExecutor,
            @Qualifier("radarExecutor") Executor radarExecutor,
            WeatherRepository repository
    ) {
        this.repository = repository;
        this.forecastExecutor = forecastExecutor;
        this.radarExecutor = radarExecutor;
    }

    @GetMapping("/weatherforecast")
    public List<WeatherForecast> getWeatherForecast(
            @RequestParam(required = false) String station,
            @RequestParam(required = false) Boolean slow) throws Exception {
        log.info("[weather-java] request served by weather-java (thread: {})", Thread.currentThread().getName());

        // Database work stays on the request thread so every query lands in the web transaction.
        // Optional ?station=KSEA picks a station; ?slow=true forces the slow anomaly query.
        WeatherRepository.Station stn;
        try {
            stn = station == null ? repository.randomStation() : repository.stationByCode(station);
        } catch (org.springframework.dao.EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "unknown station " + station);
        }
        WeatherRepository.Observation current = repository.latestObservation(stn.id());
        WeatherRepository.HighLow highLow = repository.highLow24h(stn.id(), current.observedAt());
        if (Boolean.TRUE.equals(slow) || random.nextInt(100) < slowQueryPct) {
            long anomalies = repository.anomalyScan(stn.id());
            log.warn("[weather-java] ran slow anomaly scan for {}: {} anomalies", stn.code(), anomalies);
        }
        if (random.nextInt(100) < reportLockPct) {
            log.warn("[weather-java] holding report lock on forecast_requests for {}s", reportLockSeconds);
            long locked = repository.lockRecentRequests(reportLockSeconds);
            log.warn("[weather-java] released report lock ({} rows)", locked);
        }

        // Asynchronously derive the forecast across dedicated worker threads
        CompletableFuture<Integer> tempFuture = CompletableFuture.supplyAsync(() -> {
            log.info("Computing temperature on worker thread: {}", Thread.currentThread().getName());
            try {
                Thread.sleep(20 + random.nextInt(30)); // simulate brief computation
            } catch (InterruptedException ignored) {}
            // Tomorrow's "forecast" is today's reading with a bit of drift.
            return current.temperatureC().intValue() + random.nextInt(7) - 3;
        }, forecastExecutor);

        CompletableFuture<String> summaryFuture = CompletableFuture.supplyAsync(() -> {
            log.info("Fetching summary condition on worker thread: {}", Thread.currentThread().getName());
            return current.summary();
        }, forecastExecutor);

        CompletableFuture<Void> radarFuture = CompletableFuture.runAsync(() -> {
            log.info("Syncing radar data on radar thread: {}", Thread.currentThread().getName());
            try {
                Thread.sleep(15 + random.nextInt(25));
            } catch (InterruptedException ignored) {}
        }, radarExecutor);

        // Wait for all worker threads to complete
        CompletableFuture.allOf(tempFuture, summaryFuture, radarFuture).join();

        int tempC = tempFuture.get();
        String summary = summaryFuture.get();
        repository.recordRequest(shard, stn.id(), tempC, summary);

        log.info("[weather-java] {} {} {}C {}", stn.code(), stn.city(), tempC, summary);
        return List.of(new WeatherForecast(
                LocalDate.now().plusDays(1), tempC, summary,
                stn.code(), stn.city(), current.observedAt(),
                current.temperatureC(), highLow.lowC(), highLow.highC()));
    }

    // Runtime fault-injection knobs, driven by the demo UI. Not persisted.
    @GetMapping("/admin/config")
    public Map<String, Integer> getConfig() {
        return Map.of("SLOW_QUERY_PCT", slowQueryPct, "REPORT_LOCK_PCT", reportLockPct);
    }

    @PostMapping("/admin/config")
    public Map<String, Integer> setConfig(@RequestBody Map<String, Integer> body) {
        if (body.containsKey("SLOW_QUERY_PCT")) slowQueryPct = body.get("SLOW_QUERY_PCT");
        if (body.containsKey("REPORT_LOCK_PCT")) reportLockPct = body.get("REPORT_LOCK_PCT");
        return getConfig();
    }

    @GetMapping("/threads")
    public Map<String, Object> getThreads() {
        ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
        ThreadInfo[] threadInfos = threadMXBean.dumpAllThreads(false, false);

        List<Map<String, Object>> threadsList = new ArrayList<>();
        for (ThreadInfo info : threadInfos) {
            Map<String, Object> threadData = new LinkedHashMap<>();
            threadData.put("id", info.getThreadId());
            threadData.put("name", info.getThreadName());
            threadData.put("state", info.getThreadState().toString());
            threadData.put("isSuspended", info.isSuspended());
            threadData.put("inNative", info.isInNative());
            threadsList.add(threadData);
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("threadCount", threadMXBean.getThreadCount());
        response.put("peakThreadCount", threadMXBean.getPeakThreadCount());
        response.put("daemonThreadCount", threadMXBean.getDaemonThreadCount());
        response.put("threads", threadsList);
        return response;
    }

    @GetMapping("/")
    public String index() {
        return "Weather Java Service (" + shard + ") - Multi-threaded";
    }

    @GetMapping("/health")
    public String health() {
        return "OK";
    }
}
