package com.agent.platform.tool;

import com.agent.platform.common.SafeMathEvaluator;
import com.agent.platform.entity.City;
import com.agent.platform.mapper.CityMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * Built-in ReAct Tools.
 * Security hardening: replaced SpelExpressionParser with SafeMathEvaluator (zero RCE risk).
 */
@Slf4j
@Component
public class AgentTools {

    private final CityMapper cityMapper;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;

    public AgentTools(CityMapper cityMapper, ObjectMapper objectMapper) {
        this.cityMapper = cityMapper;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5_000);
        f.setReadTimeout(10_000);
        this.restClient = RestClient.builder().requestFactory(f).build();
    }

    public static List<Map<String, String>> catalog() {
        return List.of(
                Map.of("name", "getCurrentTime", "label", "当前时间", "description", "获取当前北京时间（年月日时分秒）"),
                Map.of("name", "calculate", "label", "安全计算器", "description", "支持四则运算、括号、取模与幂运算（防注入安全解析）"),
                Map.of("name", "queryCityInfo", "label", "城市数据库查询", "description", "查询 MySQL demo_city 表中的城市常住人口、省份与简介"),
                Map.of("name", "getWeather", "label", "实时天气查询", "description", "调用 Open-Meteo 实时天气接口查询全球城市温度与风速")
        );
    }

    @Tool(description = "获取当前的日期和时间（北京时间）")
    public String getCurrentTime() {
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    @Tool(description = "计算数学表达式，支持 + - * / % ^ 和括号，例如: (3.5*8+12)/2")
    public String calculate(@ToolParam(description = "数学表达式，如 (3.5*8+12)/2") String expression) {
        try {
            BigDecimal value = SafeMathEvaluator.evaluate(expression);
            log.info("Safe calculator: {} = {}", expression, value.toPlainString());
            return "计算结果: " + value.toPlainString();
        } catch (Exception e) {
            return "表达式无法计算: " + e.getMessage();
        }
    }

    @Tool(description = "查询城市信息（常住人口、省份、简介）。数据来自平台数据库 demo_city 表。")
    public String queryCityInfo(@ToolParam(description = "城市名称，如: 北京、武汉") String cityName) {
        if (cityName == null || cityName.isBlank()) {
            return "请提供城市名称";
        }
        City city = cityMapper.selectOne(
                Wrappers.<City>lambdaQuery().eq(City::getName, cityName.trim()));
        if (city == null) {
            return "未找到城市: " + cityName + "（当前示例库包含北京、上海、广州、深圳、武汉、成都、杭州、西安、重庆、长沙）";
        }
        return String.format("城市: %s | 省份: %s | 常住人口: %d万 | 简介: %s",
                city.getName(), city.getProvince(), city.getPopulation(), city.getDescription());
    }

    @Tool(description = "直接查询任意城市的实时天气，返回温度、天气状况和风速。")
    public String getWeather(@ToolParam(description = "城市名称，如: 北京、上海、武汉") String cityName) {
        try {
            String geoJson = restClient.get()
                    .uri("https://geocoding-api.open-meteo.com/v1/search?name={city}&count=1&language=zh&format=json", cityName)
                    .retrieve().body(String.class);
            JsonNode geo = objectMapper.readTree(geoJson);
            if (geo.path("results").isEmpty()) {
                return "未找到城市: " + cityName;
            }
            double lat = geo.path("results").get(0).path("latitude").asDouble();
            double lon = geo.path("results").get(0).path("longitude").asDouble();
            String foundName = geo.path("results").get(0).path("name").asText(cityName);

            String weatherJson = restClient.get()
                    .uri("https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}"
                            + "&current=temperature_2m,weather_code,wind_speed_10m&timezone={tz}", lat, lon, "Asia/Shanghai")
                    .retrieve().body(String.class);
            JsonNode current = objectMapper.readTree(weatherJson).path("current");

            double temp = current.path("temperature_2m").asDouble();
            int code = current.path("weather_code").asInt();
            double wind = current.path("wind_speed_10m").asDouble();

            return String.format("%s当前天气: %.1f°C，%s，风速 %.1f km/h",
                    foundName, temp, weatherCodeToZh(code), wind);
        } catch (Exception e) {
            log.error("Weather lookup failed: {}", e.getMessage());
            return "天气查询失败: " + e.getMessage();
        }
    }

    private String weatherCodeToZh(int code) {
        if (code == 0) return "晴";
        if (code <= 2) return "多云";
        if (code == 3) return "阴";
        if (code <= 48) return "雾";
        if (code <= 57) return "毛毛雨";
        if (code <= 67) return "雨";
        if (code <= 77) return "雪";
        if (code <= 82) return "阵雨";
        if (code <= 86) return "阵雪";
        return "雷暴";
    }
}
