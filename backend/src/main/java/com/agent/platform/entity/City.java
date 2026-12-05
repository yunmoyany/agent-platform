package com.agent.platform.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 城市信息(演示"查数据库"工具的 demo 表实体)
 */
@Data
@TableName("demo_city")
public class City {
    /** 主键 ID(数据库自增) */
    @TableId(type = IdType.AUTO)
    private Integer id;
    /** 城市名(工具调用时按它精确匹配) */
    private String name;
    /** 省份 */
    private String province;
    private Integer population;   // 常住人口(万)
    /** 城市简介(给模型组织答案的补充信息) */
    private String description;
}