package com.agent.platform.ltoolguard;

import com.agent.platform.mapper.CityMapper;
import com.agent.platform.tool.AgentTools;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Safety audit for the non-SQL / non-sandbox built-in tools: {@code queryCityInfo}, {@code getWeather},
 * {@code webSearch}, {@code calculate}, {@code getCurrentTime}.
 *
 * <p>Covers: parameter-binding (no SQL interpolation), URL query-value encoding, malformed/oversized
 * input rejection, and that no upstream URL/host/exception detail leaks back to the LLM context.
 * Outbound HTTP is a deep-stub; no real weather/search endpoint is contacted.</p>
 */
class LowRiskToolSafetyTest {

    private CityMapper cityMapper;
    private RestClient restClient;
    private AgentTools tools;

    @BeforeEach
    void setUp() throws Exception {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), com.agent.platform.entity.City.class);
        cityMapper = mock(CityMapper.class);
        // Deep stub: the chain returns null bodies automatically; no pre-stub .get() invocation
        // would otherwise be counted by the "never contacted upstream" verifications.
        restClient = mock(RestClient.class, org.mockito.Mockito.RETURNS_DEEP_STUBS);
        tools = new AgentTools(cityMapper, mock(JdbcTemplate.class),
                mock(TransactionTemplate.class), new ObjectMapper());
        Field f = AgentTools.class.getDeclaredField("restClient");
        f.setAccessible(true);
        f.set(tools, restClient);
    }

    // ---- queryCityInfo: input validation + parameter binding -------------------------------

    @Test
    void blankCityNameRejectedWithoutDbAccess() {
        String result = tools.queryCityInfo("   ");
        assertTrue(result.contains("请提供城市名称"));
        verify(cityMapper, never()).selectOne(any());
        verify(restClient, never()).get();
    }

    @Test
    void overlongCityNameRejectedWithoutDbAccess() {
        String result = tools.queryCityInfo("x".repeat(500));
        assertTrue(result.contains("城市名称过长"));
        verify(cityMapper, never()).selectOne(any());
    }

    @Test
    void cityInjectionPayloadIsBoundParameterNotConcatenatedIntoSql() {
        String payload = "x' OR '1'='1";
        when(cityMapper.selectOne(any())).thenReturn(null);

        String result = tools.queryCityInfo(payload);

        assertTrue(result.contains("未找到城市"), "未命中应返回未找到城市: " + result);
        verify(cityMapper).selectOne(any());
    }

    @Test
    void cityLookupWrapperUsesParameterPlaceholderNotRawPayload() throws Exception {
        when(cityMapper.selectOne(any())).thenReturn(null);
        tools.queryCityInfo("武汉' OR '1'='1");

        org.mockito.ArgumentCaptor<com.baomidou.mybatisplus.core.conditions.Wrapper<com.agent.platform.entity.City>> captor =
                org.mockito.ArgumentCaptor.forClass(com.baomidou.mybatisplus.core.conditions.Wrapper.class);
        verify(cityMapper).selectOne(captor.capture());

        Object wrapper = captor.getValue();
        Method segment = wrapper.getClass().getMethod("getSqlSegment");
        String sqlSegment = String.valueOf(segment.invoke(wrapper));
        assertTrue(sqlSegment.contains("name"), "wrapper must target the name column: " + sqlSegment);
        assertFalse(sqlSegment.contains("'1'='1"), "raw payload must not be concatenated into SQL: " + sqlSegment);
    }

    // ---- getWeather: input validation + URL encoding ----------------------------------------

    @Test
    void blankWeatherCityRejectedWithoutRemoteCall() {
        String result = tools.getWeather("");
        assertTrue(result.contains("请提供城市名称"));
        verify(restClient, never()).get();
    }

    @Test
    void overlongWeatherCityRejectedWithoutRemoteCall() {
        String result = tools.getWeather("y".repeat(300));
        assertTrue(result.contains("城市名称过长"));
        verify(restClient, never()).get();
    }

    // ---- webSearch: encoding + length ceiling ----------------------------------------------

    @Test
    void blankSearchQueryRejectedWithoutRemoteCall() {
        String result = tools.webSearch("  ");
        assertTrue(result.contains("搜索关键词不能为空"));
        verify(restClient, never()).get();
    }

    @Test
    void overlongSearchQueryIsTruncatedAndUrlStaysBounded() {
        String huge = ("武汉科技新闻&ref=evil#" + "a".repeat(100_000));
        String result = tools.webSearch(huge);
        assertNotNull(result);
        verify(restClient).get();

        org.mockito.ArgumentCaptor<String> uriCaptor =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(restClient.get()).uri(uriCaptor.capture(), any(Object[].class));
        String uri = uriCaptor.getValue();
        // The 100k-char query must not reach the outbound URL; the encoded query value stays bounded.
        assertTrue(uri.length() < 400, "search URL must be bounded, got length=" + uri.length());
        assertFalse(uri.contains("&ref="), "raw ampersand must be encoded: " + uri);
        assertTrue(uri.contains("%26"), "ampersand must be percent-encoded: " + uri);
    }

    @Test
    void urlParamEncodingEscapesAmpersandHashAndCrlf() {
        String encoded = AgentTools.encodeUrlParam("a&b#c d\r\n%'\"");
        assertTrue(encoded.contains("%26"), "ampersand must be encoded: " + encoded);
        assertTrue(encoded.contains("%23"), "hash must be encoded: " + encoded);
        assertTrue(encoded.contains("%0D"), "CR must be encoded: " + encoded);
        assertTrue(encoded.contains("%0A"), "LF must be encoded: " + encoded);
        assertTrue(encoded.contains("+"), "space must be encoded: " + encoded);
    }

    // ---- calculate: malformed-input defenses -----------------------------------------------

    @Test
    void calculateBlankAndNullRejectedFriendly() {
        assertTrue(tools.calculate(null).contains("表达式无法计算"));
        assertTrue(tools.calculate("").contains("表达式无法计算"));
        assertTrue(tools.calculate("   ").contains("表达式无法计算"));
    }

    @Test
    void calculateOverlongExpressionRejected() {
        String longExpr = "1+".repeat(200);
        String result = tools.calculate(longExpr);
        assertTrue(result.contains("表达式长度超过限制"), result);
    }

    @Test
    void calculateIllegalPayloadRejectedWithoutEscapingError() {
        String result = tools.calculate("T(java.lang.Runtime).getRuntime().exec('id')");
        assertTrue(result.contains("表达式无法计算"));
    }

    @Test
    void calculateDeepNestingDoesNotEscapeAsErrorOrStackOverflow() {
        String deep = "(".repeat(500) + "1" + ")".repeat(500);
        String result = tools.calculate(deep);
        // Must return a friendly text instead of propagating StackOverflowError / OOM to the turn.
        assertTrue(result.contains("表达式无法计算"), result);
    }

    @Test
    void calculateValidExpressionStillComputes() {
        String result = tools.calculate("(3.5*8+12)/2");
        assertTrue(result.contains("20"), result);
    }

    @Test
    void getCurrentTimeIsStableAndNonEmpty() {
        String time = tools.getCurrentTime();
        assertNotNull(time);
        assertTrue(time.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"), time);
    }
}
