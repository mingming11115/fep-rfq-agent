package com.naura.rfq.service;

import com.naura.rfq.common.exception.BusinessException;
import com.naura.rfq.mapper.MonitorMapper;
import com.naura.rfq.security.CurrentUser;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 系统管理员运行监控：聚合解析任务、项目、需求、审计与活跃用户，一次返回完整快照。 */
@Service
@Slf4j
public class MonitorService {

    /** 近 7 天统计窗口（天）。 */
    private static final int WINDOW_DAYS = 7;
    /** 趋势窗口（天）。 */
    private static final int TREND_DAYS = 14;
    /** 列表返回条数上限。 */
    private static final int LIST_LIMIT = 8;
    /** 活跃用户排行上限。 */
    private static final int USER_LIMIT = 6;

    @Autowired
    private MonitorMapper mapper;

    /** 概览指标：项目 / 需求 / 解析任务 / 审计活跃度。 */
    public record Overview(long projectTotal, long projectActive, long projectArchived, long projectActive7d,
            long requirementTotal, long requirementVisible, long requirementExcluded,
            long runTotal, long runSuccess, long runFailed, long runRunning, long runLast7d,
            Double runSuccessRate, Double runAvgSeconds,
            long activeUsers, long totalEvents, long failedEvents, long touchedTypes) {}

    /** 业务转化指标：应答覆盖、比对召回、推荐结论、结论采纳。 */
    public record Business(double answerRate, long answered, long answerTotal,
            double recallRate, long recalled, long compared,
            double recommendRate, long recommended,
            double adoptRate, long adopted, long adoptBase) {}

    /** 完整监控快照：概览 + 业务转化 + 各维度分布与明细。 */
    public record MonitorSnapshot(Overview overview, Business business, List<Map<String, Object>> stages,
            List<Map<String, Object>> trend, List<Map<String, Object>> recentRuns,
            List<Map<String, Object>> recentEvents, List<Map<String, Object>> activeUsers,
            List<Map<String, Object>> buStats, Instant generatedAt) {}

    @Transactional(readOnly = true)
    public MonitorSnapshot overview(CurrentUser user) {
        requireAdmin(user);
        Instant now = Instant.now();
        Instant window = now.minus(WINDOW_DAYS, ChronoUnit.DAYS);
        Instant trendFrom = now.minus(TREND_DAYS, ChronoUnit.DAYS);
        Map<String, Object> project = mapper.projectStats();
        Map<String, Object> requirement = mapper.requirementStats();
        Map<String, Object> run = mapper.runStats();
        Map<String, Object> audit = mapper.recentWindowStats(window);
        Overview overview = buildOverview(project, requirement, run, audit);
        Business business = buildBusiness(mapper.answerStats(), mapper.matchStats());
        return new MonitorSnapshot(overview, business, mapper.stageDistribution(), mapper.dailyRunTrend(trendFrom),
                mapper.recentRuns(LIST_LIMIT), mapper.recentEvents(LIST_LIMIT),
                mapper.activeUsers(window, USER_LIMIT), mapper.buStats(), now);
    }

    private Business buildBusiness(Map<String, Object> answer, Map<String, Object> match) {
        long answerTotal = count(answer.get("total"));
        long answered = count(answer.get("answered"));
        long compared = count(match.get("compared"));
        long recalled = count(match.get("recalled"));
        long recommended = count(match.get("recommended"));
        long adoptBase = count(match.get("confirmedRecommended"));
        long adopted = count(match.get("adopted"));
        return new Business(
                rate(answered, answerTotal), answered, answerTotal,
                rate(recalled, compared), recalled, compared,
                rate(recommended, compared), recommended,
                rate(adopted, adoptBase), adopted, adoptBase);
    }

    private void requireAdmin(CurrentUser user) {
        if (!user.systemAdmin()) {
            throw new BusinessException(403, "仅系统管理员可以访问运行监控");
        }
    }

    private Overview buildOverview(Map<String, Object> project, Map<String, Object> requirement,
            Map<String, Object> run, Map<String, Object> audit) {
        long runTotal = count(run.get("total"));
        long runSuccess = count(run.get("success"));
        Double successRate = runTotal == 0 ? null : round(runSuccess * 100.0 / runTotal);
        return new Overview(
                count(project.get("total")), count(project.get("active")), count(project.get("archived")),
                count(project.get("active7d")),
                count(requirement.get("total")), count(requirement.get("visible")), count(requirement.get("excluded")),
                runTotal, runSuccess, count(run.get("failed")), count(run.get("running")), count(run.get("last7d")),
                successRate, decimal(run.get("avgSeconds")),
                count(audit.get("activeUsers")), count(audit.get("totalEvents")),
                count(audit.get("failedEvents")), count(audit.get("touchedTypes")));
    }

    private static long count(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }

    private static Double decimal(Object value) {
        if (value instanceof Number number) {
            return round(number.doubleValue());
        }
        return null;
    }

    private static double rate(long part, long total) {
        return total == 0 ? 0 : round(part * 100.0 / total);
    }

    private static double round(double value) {
        return Math.round(value * 10) / 10.0;
    }
}
