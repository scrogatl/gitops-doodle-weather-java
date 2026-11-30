package com.doodle.weather;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;

public record WeatherForecast(
        LocalDate date,
        int temperatureC,
        String summary,
        String station,
        String city,
        LocalDateTime observedAt,
        BigDecimal currentC,
        BigDecimal low24hC,
        BigDecimal high24hC
) {
    @JsonProperty("temperatureF")
    public int temperatureF() {
        return 32 + (int) (temperatureC / 0.5556);
    }
}
