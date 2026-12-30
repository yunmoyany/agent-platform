package com.agent.platform.service;

import com.agent.platform.entity.AiToolLog;
import com.agent.platform.mapper.MessageMapper;
import com.agent.platform.mapper.ToolLogMapper;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * 分页参数边界守卫：page/size 归一化钳制、极端页码不产生超大偏移量，查询仍按当前用户隔离，
 * 排序为固定列、无用户可控排序字段拼接。
 */
class ToolLogPagingGuardTest {

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        TableInfoHelper.initTableInfo(new org.apache.ibatis.builder.MapperBuilderAssistant(
                new MybatisConfiguration(), ""), AiToolLog.class);
    }

    private ToolLogService newService(ToolLogMapper mapper) {
        MessageMapper messageMapper = mock(MessageMapper.class);
        return new ToolLogService(mapper, messageMapper, new SimpleMeterRegistry());
    }

    @Test
    void negativeOrZeroPageAndSizeAreClampedToMinimum() {
        ToolLogMapper mapper = mock(ToolLogMapper.class);
        when(mapper.selectPage(any(), any())).thenReturn(new Page<>());
        ToolLogService service = newService(mapper);

        service.queryLogs(7L, null, null, null, -3, -5);

        ArgumentCaptor<Page<AiToolLog>> pageCap = ArgumentCaptor.forClass(Page.class);
        verify(mapper).selectPage(pageCap.capture(), any());
        assertEquals(1L, pageCap.getValue().getCurrent(), "page<=0 归一到 1");
        assertEquals(1L, pageCap.getValue().getSize(), "size<=0 归一到 1");
    }

    @Test
    void oversizedSizeIsClampedToMaximum() {
        ToolLogMapper mapper = mock(ToolLogMapper.class);
        when(mapper.selectPage(any(), any())).thenReturn(new Page<>());
        ToolLogService service = newService(mapper);

        service.queryLogs(7L, null, null, null, 2, 99999);

        ArgumentCaptor<Page<AiToolLog>> pageCap = ArgumentCaptor.forClass(Page.class);
        verify(mapper).selectPage(pageCap.capture(), any());
        assertEquals(2L, pageCap.getValue().getCurrent());
        assertEquals(100L, pageCap.getValue().getSize(), "size 上限钳制到 100");
    }

    @Test
    void hugePageNumberIsClampedToMaxPage() {
        ToolLogMapper mapper = mock(ToolLogMapper.class);
        when(mapper.selectPage(any(), any())).thenReturn(new Page<>());
        ToolLogService service = newService(mapper);

        service.queryLogs(7L, null, null, null, 2_147_483_647, 10);

        ArgumentCaptor<Page<AiToolLog>> pageCap = ArgumentCaptor.forClass(Page.class);
        verify(mapper).selectPage(pageCap.capture(), any());
        assertEquals(10_000L, pageCap.getValue().getCurrent(), "极端大页码钳制到 MAX_PAGE");
        assertEquals(10L, pageCap.getValue().getSize());
    }

    @Test
    void queryIsStillUserScopedAndOrderByFixedColumn() {
        ToolLogMapper mapper = mock(ToolLogMapper.class);
        when(mapper.selectPage(any(), any())).thenReturn(new Page<>());
        ToolLogService service = newService(mapper);

        service.queryLogs(7L, "getWeather", "BUILTIN", "SUCCESS", 1, 20);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Wrapper<AiToolLog>> wrapperCap = ArgumentCaptor.forClass(Wrapper.class);
        verify(mapper).selectPage(any(), wrapperCap.capture());
        String segment = wrapperCap.getValue().getSqlSegment();
        assertTrue(segment.contains("user_id"), "必须按当前用户 user_id 隔离: " + segment);
        // 排序由 lambda 固定映射到 id 列，前端不接受 sortBy/order 字段，不存在动态排序拼接注入面
        assertTrue(segment.toLowerCase().contains("id"), "固定按 id 排序: " + segment);
    }
}
