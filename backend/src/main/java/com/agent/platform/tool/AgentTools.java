package com.agent.platform.tool;

import com.agent.platform.entity.City;
import com.agent.platform.mapper.CityMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * 智能体工具集(阶段 2)
 *
 * 每个 @Tool 方法 = 一件"工具"。模型看到工具描述后,觉得需要时会:
 *   1. 输出结构化 JSON 请求(工具名 + 参数)
 *   2. Spring AI 框架执行方法
 *   3. 把结果回填给模型
 *   4. 模型再组织最终回答  (这就是 ReAct 循环的核心一环)
 *
 * 工具的返回建议用"半结构化文本"(人话+关键数字),模型容易组织答案。
 */
@Slf4j
@Component
public class AgentTools {

    /** 查库工具的数据来源:demo_city 城市表 */
    private final CityMapper cityMapper;
    /** 调 open-meteo 免费天气 API 的 HTTP 客户端 */
    private final RestClient restClient = RestClient.builder().build();
    /** 解析天气 API 返回的 JSON */
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** SpEL 表达式解析器:计算器工具用它求值 */
    private final SpelExpressionParser spelParser = new SpelExpressionParser();

    /** 构造器注入 CityMapper */
    public AgentTools(CityMapper cityMapper) {
        this.cityMapper = cityMapper;
    }

    // ==================== 1. 当前时间 ====================

    /** 工具:获取当前时间(北京时间,格式 yyyy-MM-dd HH:mm:ss) */
    @Tool(description = "获取当前的日期和时间(北京时间)")
    public String getCurrentTime() {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    // ==================== 2. 计算器 ====================

    /**
     * 工具:计算数学表达式(用 SpEL 解析求值)
     *
     * @param expression 四则运算表达式,支持 + - * / 与括号
     * @return "计算结果: xxx";表达式非法时返回错误提示(不抛异常,保证工具调用不中断)
     */
    @Tool(description = "计算数学表达式,支持 + - * / 和括号,例如: (3.5*8+12)/2")
    public String calculate(@ToolParam(description = "数学表达式,如 (3.5*8+12)/2") String expression) {
        try {
            Object value = spelParser.parseExpression(expression).getValue();
            log.info("计算器: {} = {}", expression, value);
            return "计算结果: " + value;
        } catch (Exception e) {
            return "表达式无法计算: " + e.getMessage();
        }
    }

    // ==================== 3. 查数据库 ====================

    /**
     * 工具:按城市名查数据库(demo_city 表)
     *
     * @param cityName 城市名(需与表中 name 完全一致,如"北京")
     * @return 省份/常住人口/简介的半结构化文本;查不到返回提示语
     */
    @Tool(description = "查询城市信息(常住人口、省份、简介)。数据来自平台数据库 demo_city 表。")
    public String queryCityInfo(@ToolParam(description = "城市名称,如:北京、武汉") String cityName) {
        City city = cityMapper.selectOne(
                Wrappers.<City>lambdaQuery().eq(City::getName, cityName)
        );
        if (city == null) {
            return "未找到城市: " + cityName + ",请确认城市名称是否正确";
        }
        return String.format("城市:%s,省份:%s,常住人口:%d万,简介:%s",
                city.getName(), city.getProvince(), city.getPopulation(), city.getDescription());
    }

    // ==================== 4. 天气查询(open-meteo 免费API) ====================

    /**
     * 工具:查城市实时天气(open-meteo 免费 API,无需 key)
     * 两步走:城市名 → 经纬度(地理编码),经纬度 → 实时天气(温度/天气码/风速)
     *
     * @param cityName 中文城市名
     * @return "城市当前天气:xx.x°C,状况,风速xx.xkm/h";查不到或异常时返回错误提示
     */
    @Tool(description = "直接查询城市实时天气,返回温度、天气状况和风速。可以查询任何城市的天气。")
    public String getWeather(@ToolParam(description = "城市名称,如:北京、上海、武汉,可以直接用中文城市名") String cityName) {
        try {
            // 第一步:城市名 → 经纬度(地理编码)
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

            // 第二步:经纬度 → 实时天气
            // timezone 走 {tz} 参数让 RestClient 自动 URL 编码(硬编码 %2F 会被二次编码成 %252F → Invalid timezone)
            String weatherJson = restClient.get()
                    .uri("https://api.open-meteo.com/v1/forecast?latitude={lat}&longitude={lon}"
                            + "&current=temperature_2m,weather_code,wind_speed_10m&timezone={tz}", lat, lon, "Asia/Shanghai")
                    .retrieve().body(String.class);
            JsonNode current = objectMapper.readTree(weatherJson).path("current");

            double temp = current.path("temperature_2m").asDouble();
            int code = current.path("weather_code").asInt();
            double wind = current.path("wind_speed_10m").asDouble();

            return String.format("%s当前天气:%.1f°C,%s,风速%.1fkm/h",
                    foundName, temp, weatherCodeToZh(code), wind);
        } catch (Exception e) {
            log.error("天气查询失败: {}", e.getMessage());
            return "天气查询失败: " + e.getMessage();
        }
    }

    /** WMO 天气代码 → 中文描述 */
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