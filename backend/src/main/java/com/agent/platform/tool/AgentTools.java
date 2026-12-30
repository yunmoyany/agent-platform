package com.agent.platform.tool;

import com.agent.platform.common.SafeMathEvaluator;
import com.agent.platform.common.SafeSqlValidator;
import com.agent.platform.common.SqlResultMasker;
import com.agent.platform.common.SqlToolTableGuard;
import com.agent.platform.config.SqlToolProperties;
import com.agent.platform.entity.City;
import com.agent.platform.mapper.CityMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.math.BigDecimal;
import java.net.URLEncoder;
import java.sql.ResultSetMetaData;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Built-in Production ReAct Tools:
 *   - SafeMathEvaluator (RCE-proof arithmetic)
 *   - Real-time Web Search (Bing CN)
 *   - Controlled Read-Only Text-to-SQL (Schema inspection + allowlisted SELECT guardrail)
 *   - Live Weather (Open-Meteo) + Time + City lookup
 */
@Slf4j
@Component
public class AgentTools {

    private static final Pattern BING_BLOCK = Pattern.compile("<li class=\"b_algo\"[\\s\\S]*?</li>");
    private static final Pattern BING_LINK = Pattern.compile("<h2[^>]*><a[^>]*href=\"([^\"]+)\"[^>]*>([\\s\\S]*?)</a>");
    private static final Pattern BING_SNIPPET = Pattern.compile("<p[^>]*>([\\s\\S]*?)</p>");

    /** Defensive input ceilings for LLM-generated tool arguments (mirror the evaluator's own 256 char cap). */
    private static final int MAX_CITY_NAME_LENGTH = 64;
    private static final int MAX_SEARCH_QUERY_LENGTH = 200;
    private static final int MAX_CALC_EXPRESSION_LENGTH = 256;

    private final CityMapper cityMapper;
    private final JdbcTemplate sqlToolJdbcTemplate;
    private final TransactionTemplate readOnlyTxTemplate;
    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final SqlToolProperties sqlToolProperties;
    private final MeterRegistry meterRegistry;

    /**
     * Backward-compatible constructor used by existing unit tests; defaults to built-in
     * read-only SQL settings and a no-op in-memory registry.
     */
    public AgentTools(CityMapper cityMapper,
                      @Qualifier("sqlToolJdbcTemplate") JdbcTemplate sqlToolJdbcTemplate,
                      @Qualifier("sqlToolTxTemplate") TransactionTemplate readOnlyTxTemplate,
                      ObjectMapper objectMapper) {
        this(cityMapper, sqlToolJdbcTemplate, readOnlyTxTemplate, objectMapper, null, null);
    }

    @Autowired
    public AgentTools(CityMapper cityMapper,
                      @Qualifier("sqlToolJdbcTemplate") JdbcTemplate sqlToolJdbcTemplate,
                      @Qualifier("sqlToolTxTemplate") TransactionTemplate readOnlyTxTemplate,
                      ObjectMapper objectMapper,
                      SqlToolProperties sqlToolProperties,
                      @Autowired(required = false) MeterRegistry meterRegistry) {
        this.cityMapper = cityMapper;
        this.sqlToolJdbcTemplate = sqlToolJdbcTemplate;
        this.readOnlyTxTemplate = readOnlyTxTemplate;
        this.objectMapper = objectMapper;
        this.sqlToolProperties = sqlToolProperties != null ? sqlToolProperties : new SqlToolProperties();
        this.meterRegistry = meterRegistry != null ? meterRegistry : new SimpleMeterRegistry();
        SimpleClientHttpRequestFactory f = new SimpleClientHttpRequestFactory();
        f.setConnectTimeout(5_000);
        f.setReadTimeout(12_000);
        this.restClient = RestClient.builder().requestFactory(f).build();
    }

    public static List<Map<String, String>> catalog() {
        return List.of(
                Map.of("name", "getCurrentTime", "label", "当前时间", "risk", "LOW",
                        "description", "获取当前北京时间（年月日时分秒）"),
                Map.of("name", "calculate", "label", "安全计算器", "risk", "LOW",
                        "description", "四则/括号/取模/幂运算（自研防注入解析器）"),
                Map.of("name", "webSearch", "label", "实时联网搜索", "risk", "LOW",
                        "description", "通过 Bing CN 实时检索网页资讯并返回 Top-5 摘要与链接"),
                Map.of("name", "inspectAnalyticsTables", "label", "查看分析库表结构", "risk", "LOW",
                        "description", "列出 Text-to-SQL 白名单分析表及其字段说明"),
                Map.of("name", "executeReadOnlySql", "label", "受控只读 Text-to-SQL", "risk", "HIGH",
                        "description", "执行白名单只读 SELECT 统计分析（默认需人工审批 HITL）"),
                Map.of("name", "getWeather", "label", "实时天气查询", "risk", "LOW",
                        "description", "调用 Open-Meteo 实时天气接口查询全球城市温度与风速"),
                Map.of("name", "queryCityInfo", "label", "城市数据查询", "risk", "LOW",
                        "description", "查询 demo_city 表中的城市常住人口、省份与简介"),
                Map.of("name", "executeSandboxPython", "label", "沙箱 Python 执行", "risk", "HIGH",
                        "description", "在 Docker 隔离沙箱中运行 Python 代码（需管理员开启沙箱，建议同时勾选下方沙箱 HITL 审批）")
        );
    }

    @Tool(description = "获取当前的日期和时间（北京时间）")
    public String getCurrentTime() {
        return LocalDateTime.now(ZoneId.of("Asia/Shanghai"))
                .format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    @Tool(description = "计算数学表达式，支持 + - * / % ^ 和括号，例如: (3.5*8+12)/2")
    public String calculate(@ToolParam(description = "数学表达式，如 (3.5*8+12)/2") String expression) {
        if (expression == null || expression.isBlank()) {
            return "表达式无法计算: 表达式不能为空";
        }
        String expr = expression.trim();
        if (expr.length() > MAX_CALC_EXPRESSION_LENGTH) {
            return "表达式无法计算: 表达式长度超过限制(" + MAX_CALC_EXPRESSION_LENGTH + ")";
        }
        try {
            BigDecimal value = SafeMathEvaluator.evaluate(expr);
            log.info("Safe calculator: {} = {}", expr, value.toPlainString());
            return "计算结果: " + value.toPlainString();
        } catch (IllegalArgumentException iae) {
            // Evaluator messages are whitelisted-language, safe to surface to the caller.
            return "表达式无法计算: " + iae.getMessage();
        } catch (Throwable t) {
            // Defensive: never let a StackOverflowError/OOM from a malformed expression escape the SSE turn.
            log.warn("Calculator rejected expression: {}", t.getClass().getSimpleName());
            return "表达式无法计算: 表达式格式不合法，请使用四则运算、取模、幂运算与括号";
        }
    }

    @Tool(description = "实时联网搜索最新资讯、技术文档或事实信息，返回 Top-5 标题、摘要与链接。")
    public String webSearch(@ToolParam(description = "搜索关键词，尽量简洁精准") String query) {
        if (query == null || query.isBlank()) {
            return "搜索关键词不能为空";
        }
        String trimmed = query.trim();
        if (trimmed.length() > MAX_SEARCH_QUERY_LENGTH) {
            trimmed = trimmed.substring(0, MAX_SEARCH_QUERY_LENGTH);
        }
        try {
            // URLEncoder percent-encodes &, #, %, space and CR/LF so the query value cannot break
            // the query-string structure or smuggle header-injection characters.
            String encoded = encodeUrlParam(trimmed);
            String html = restClient.get()
                    .uri("https://cn.bing.com/search?q=" + encoded + "&mkt=zh-CN")
                    .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/126.0 Safari/537.36")
                    .header("Accept-Language", "zh-CN,zh;q=0.9")
                    .retrieve()
                    .body(String.class);

            if (html == null || html.isBlank()) {
                return "未获取到搜索结果";
            }
            List<String> items = new ArrayList<>();
            Matcher m = BING_BLOCK.matcher(html);
            while (m.find() && items.size() < 5) {
                String block = m.group();
                Matcher lm = BING_LINK.matcher(block);
                if (!lm.find()) continue;
                String href = lm.group(1);
                String title = stripHtml(lm.group(2));
                String snippet = "";
                Matcher sm = BING_SNIPPET.matcher(block);
                if (sm.find()) {
                    snippet = stripHtml(sm.group(1));
                }
                if (!title.isBlank()) {
                    items.add((items.size() + 1) + ". " + title + "\n   摘要: " + snippet + "\n   链接: " + href);
                }
            }
            if (items.isEmpty()) {
                return "联网搜索未解析到有效结果（关键词: " + trimmed + "）";
            }
            return "联网搜索结果（Bing CN Top-" + items.size() + "）:\n" + String.join("\n", items);
        } catch (Exception e) {
            // Never echo upstream URL/host/body back into the LLM context or tool logs.
            log.warn("Web search failed: {}", e.getClass().getSimpleName());
            return "联网搜索暂时不可用（内部原因已记录服务端日志）";
        }
    }

    @Tool(description = "查看平台只读分析数据库的白名单表结构（用于 Text-to-SQL 查询前了解字段名）")
    public String inspectAnalyticsTables() {
        return """
                允许只读 SELECT 查询的白名单分析表（严禁查询 sys_user / ai_model_provider）：
                1. ai_session (id, user_id, agent_id, title, model_name, message_count, created_time, updated_time)
                2. ai_message (id, session_id, user_id, role, prompt_tokens, completion_tokens, latency_ms, created_time)
                3. ai_knowledge_base (id, user_id, name, description, chunk_size, chunk_overlap, doc_count, created_time)
                4. ai_document (id, kb_id, user_id, filename, file_type, file_size, chunk_count, status, created_time)
                5. ai_tool_log (id, user_id, session_id, tool_name, tool_source, status, cost_time_ms, created_time)
                6. ai_agent (id, user_id, name, model_name, temperature, rag_top_k, is_builtin)
                7. ai_eval_run (id, kb_id, top_k, total_cases, vector_recall, keyword_recall, hybrid_recall, vector_mrr, hybrid_mrr, created_time)
                8. demo_city (id, name, province, population, description)
                """;
    }

    @Tool(description = "执行受控只读 SQL（仅允许白名单分析表的单条 SELECT 语句，自动注入当前租户隔离条件并限制最多返回 50 行）。执行前建议先调用 inspectAnalyticsTables 确认字段名。")
    public String executeReadOnlySql(@ToolParam(description = "标准 MySQL 只读 SELECT 查询语句，如 SELECT tool_name, COUNT(*) AS cnt FROM ai_tool_log GROUP BY tool_name") String sql) {
        long startNanos = System.nanoTime();
        String outcome = "success";
        int sqlLength = sql == null ? 0 : sql.length();
        try {
            Long tenantUserId = ToolContextHolder.currentUserId();
            String safeSql = SafeSqlValidator.validateForTenant(sql, tenantUserId);
            // Second-layer guard: configurable dynamic allowlist + hard-deny sensitive tables
            // + anti-bypass check preventing sensitive columns (even inside expressions) from escaping under aliases.
            SqlToolTableGuard.checkAllowed(safeSql, sqlToolProperties.normalizedAllowedTables(),
                    sqlToolProperties.normalizedMaskedColumns());
            // Combine AST-resolved source column names (works for tenant-rewritten aliases) with live JDBC
            // ResultSetMetaData#getColumnName so sensitive columns stay masked even behind benign aliases.
            Map<String, String> astSourceByLabel = SqlToolTableGuard.deriveSourceColumnsByLabel(safeSql);
            Map<String, String> sourceByLabel = new LinkedHashMap<>();
            List<Map<String, Object>> rows = readOnlyTxTemplate.execute(status ->
                    sqlToolJdbcTemplate.query(safeSql, (ResultSetExtractor<List<Map<String, Object>>>) rs -> {
                        ResultSetMetaData meta = rs.getMetaData();
                        int cols = meta.getColumnCount();
                        sourceByLabel.clear();
                        for (int i = 1; i <= cols; i++) {
                            String label = meta.getColumnLabel(i);
                            String jdbcCol = meta.getColumnName(i);
                            String astCol = astSourceByLabel.get(label);
                            if (astCol != null && !astCol.isBlank()) {
                                sourceByLabel.put(label, astCol);
                            } else if (jdbcCol != null && !jdbcCol.isBlank()) {
                                sourceByLabel.put(label, jdbcCol);
                            }
                        }
                        List<Map<String, Object>> result = new ArrayList<>();
                        while (rs.next()) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (int i = 1; i <= cols; i++) {
                                row.put(meta.getColumnLabel(i), rs.getObject(i));
                            }
                            result.add(row);
                        }
                        return result;
                    }));
            // Mask sensitive columns by output label and source column name before rendering to LLM.
            rows = SqlResultMasker.maskRows(rows, sqlToolProperties.normalizedMaskedColumns(), sourceByLabel);
            if (rows == null || rows.isEmpty()) {
                return "SQL 执行成功（" + safeSql + "），返回 0 条记录。";
            }
            List<String> cols = new ArrayList<>(rows.get(0).keySet());
            StringBuilder sb = new StringBuilder("SQL 执行成功（返回 ").append(rows.size()).append(" 行）：\n");
            sb.append("| ").append(String.join(" | ", cols)).append(" |\n");
            sb.append("| ").append(String.join(" | ", cols.stream().map(c -> "---").toList())).append(" |\n");
            int limit = Math.min(rows.size(), 30);
            for (int i = 0; i < limit; i++) {
                Map<String, Object> r = rows.get(i);
                List<String> vals = cols.stream()
                        .map(c -> String.valueOf(r.getOrDefault(c, ""))
                                .replace("|", "\\|").replace("\r", " ").replace("\n", " "))
                        .toList();
                sb.append("| ").append(String.join(" | ", vals)).append(" |\n");
            }
            return sb.toString();
        } catch (IllegalArgumentException iae) {
            outcome = "error";
            // Fixed developer-authored message only: never echo SQL fragments, table names or parser tokens.
            return "SQL 安全校验或执行失败：查询未通过只读安全策略（仅允许白名单分析表的单条只读 SELECT，"
                    + "禁止越权访问、危险函数及敏感列改名绕过脱敏）。";
        } catch (Exception e) {
            outcome = "error";
            // Full stack trace stays in server logs only — never leak JDBC URLs, hosts, DB names or credentials
            // to the LLM context, SSE tool_end previews, or persisted tool logs.
            log.warn("Read-only SQL tool execution failed: {}", e.getClass().getSimpleName(), e);
            return "SQL 安全校验或执行失败：数据库执行异常（内部原因已记录服务端日志），"
                    + "请核对表名与列名是否符合 inspectAnalyticsTables 说明后重试。";
        } finally {
            recordSqlToolMetrics(startNanos, outcome, sqlLength);
        }
    }

    /**
     * Records the query timer and slow-query counter. The WARN log for slow queries carries only
     * elapsed time and SQL length — never the SQL text, bound parameters or result contents.
     */
    private void recordSqlToolMetrics(long startNanos, String outcome, int sqlLength) {
        long elapsedNanos = System.nanoTime() - startNanos;
        meterRegistry.timer("sql.tool.query", "outcome", outcome)
                .record(elapsedNanos, TimeUnit.NANOSECONDS);
        long slowThresholdNanos = TimeUnit.MILLISECONDS.toNanos(sqlToolProperties.getSlowQueryMs());
        if (elapsedNanos >= slowThresholdNanos) {
            meterRegistry.counter("sql.tool.slow").increment();
            log.warn("SQL tool slow query: elapsedMs={}, sqlLength={}",
                    elapsedNanos / 1_000_000, sqlLength);
        }
    }

    @Tool(description = "查询城市信息（常住人口、省份、简介）。数据来自平台数据库 demo_city 表。")
    public String queryCityInfo(@ToolParam(description = "城市名称，如: 北京、武汉") String cityName) {
        if (cityName == null || cityName.isBlank()) {
            return "请提供城市名称";
        }
        String name = cityName.trim();
        if (name.length() > MAX_CITY_NAME_LENGTH) {
            return "城市名称过长，请输入有效的城市名";
        }
        // MP lambdaQuery renders an indexed #{?} parameter binding; the name is never concatenated
        // into the SQL text, so no LIKE/string-interpolation injection is possible.
        City city = cityMapper.selectOne(
                Wrappers.<City>lambdaQuery().eq(City::getName, name));
        if (city == null) {
            return "未找到城市: " + name + "（示例库包含北京、上海、广州、深圳、武汉、成都、杭州、西安、重庆、长沙）";
        }
        return String.format("城市: %s | 省份: %s | 常住人口: %d万 | 简介: %s",
                city.getName(), city.getProvince(), city.getPopulation(), city.getDescription());
    }

    @Tool(description = "直接查询任意城市的实时天气，返回温度、天气状况和风速。")
    public String getWeather(@ToolParam(description = "城市名称，如: 北京、上海、武汉") String cityName) {
        if (cityName == null || cityName.isBlank()) {
            return "请提供城市名称";
        }
        String name = cityName.trim();
        if (name.length() > MAX_CITY_NAME_LENGTH) {
            return "城市名称过长，请输入有效的城市名";
        }
        try {
            // Template variable {city} is percent-encoded by the HTTP builder, so '&', '#' and
            // CR/LF in the city name cannot alter the query string or smuggle header injection.
            String geoJson = restClient.get()
                    .uri("https://geocoding-api.open-meteo.com/v1/search?name={city}&count=1&language=zh&format=json", name)
                    .retrieve().body(String.class);
            JsonNode geo = objectMapper.readTree(geoJson);
            if (geo.path("results").isEmpty()) {
                return "未找到城市: " + name;
            }
            double lat = geo.path("results").get(0).path("latitude").asDouble();
            double lon = geo.path("results").get(0).path("longitude").asDouble();
            String foundName = geo.path("results").get(0).path("name").asText(name);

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
            // Never echo upstream URL/host/body back into the LLM context or tool logs.
            log.warn("Weather lookup failed: {}", e.getClass().getSimpleName());
            return "天气查询暂时不可用（内部原因已记录服务端日志）";
        }
    }

    /** Percent-encodes a single query-string value; exposed for the encoding-contract unit test. */
    public static String encodeUrlParam(String raw) {
        return URLEncoder.encode(raw, StandardCharsets.UTF_8);
    }

    private String stripHtml(String s) {
        if (s == null) return "";
        return s.replaceAll("<[^>]+>", "")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&nbsp;", " ")
                .replaceAll("\\s+", " ")
                .trim();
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
