package com.naura.rfq.mapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

/** 系统管理员运行监控：只读聚合查询，按列别名返回驼峰键。 */
@Mapper
public interface MonitorMapper {

    Map<String, Object> projectStats();

    List<Map<String, Object>> stageDistribution();

    Map<String, Object> requirementStats();

    Map<String, Object> runStats();

    Map<String, Object> recentWindowStats(@Param("from") Instant from);

    List<Map<String, Object>> dailyRunTrend(@Param("from") Instant from);

    List<Map<String, Object>> recentRuns(@Param("limit") int limit);

    List<Map<String, Object>> recentEvents(@Param("limit") int limit);

    List<Map<String, Object>> activeUsers(@Param("from") Instant from, @Param("limit") int limit);

    List<Map<String, Object>> buStats();

    Map<String, Object> answerStats();

    Map<String, Object> matchStats();
}
