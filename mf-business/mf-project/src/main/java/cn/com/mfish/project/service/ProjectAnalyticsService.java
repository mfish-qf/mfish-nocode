package cn.com.mfish.project.service;

import cn.com.mfish.project.dict.PmDictCodes;
import cn.com.mfish.project.dict.PmDictService;
import cn.com.mfish.project.dto.ProjectProgressVO;
import cn.com.mfish.project.dto.WeeklyReportVO;
import cn.com.mfish.project.dto.WorkloadByPersonVO;
import cn.com.mfish.project.dto.IterationHealthVO;
import cn.com.mfish.project.dto.OverdueBreakdownVO;
import cn.com.mfish.project.dto.DeliveryTrendVO;
import cn.com.mfish.project.dto.ScheduleQualityVO;
import cn.com.mfish.project.dto.RequirementStructureVO;
import cn.com.mfish.project.dto.DelayCauseAnalysisVO;
import cn.com.mfish.project.dto.ScheduleConfigDTO;
import cn.com.mfish.project.utils.ScheduleDateUtils;
import cn.com.mfish.project.entity.PmDevSchedule;
import cn.com.mfish.project.entity.PmIteration;
import cn.com.mfish.project.entity.PmRequirement;
import cn.com.mfish.project.mapper.PmDevScheduleMapper;
import cn.com.mfish.project.mapper.PmIterationMapper;
import cn.com.mfish.project.mapper.PmRequirementMapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * @description: 项目进度汇总服务
 * 用单次投影查询(只取聚合所需列)替代"拉全量需求列表再让 LLM 自己汇总"，
 * 把需求/迭代的明细大字段排除在返回之外，从源头压低 AI 分析的 token 消耗。
 * 租户隔离由调用方(AnalyticsController)的 @DataScopes 注解注入 WHERE tenant_id 实现。
 * @author: mfish
 * @date: 2026-11-03
 * @version: V2.4.1
 */
@Service
public class ProjectAnalyticsService {

    @Resource
    private PmRequirementMapper requirementMapper;
    @Resource
    private PmIterationMapper iterationMapper;
    @Resource
    private PmDevScheduleMapper devScheduleMapper;
    @Resource
    private cn.com.mfish.project.mapper.PmIterationTestNodeMapper iterationTestNodeMapper;
    @Resource
    private PmScheduleConfigService scheduleConfigService;
    @Resource
    private PmDictService pmDictService;

    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 归档标记：版本状态为"已发布"即视为已归档（与 PmRequirementServiceImpl 同口径） */
    private static final String ARCHIVED_STATUS = "已发布";

    /** 单版本「本周完成/本周推进」功能点短名上限，控制返回体 token */
    private static final int MAX_WEEK_FEATURES = 20;

    /** 单版本「整体内容主题」上限，控制返回体 token */
    private static final int MAX_SCOPE_THEMES = 12;

    /** 本周排期需求「功能描述」摘要长度上限(字)：本周排期需求通常 <30 条，给足归纳素材 */
    private static final int MAX_WEEK_DESC_LEN = 180;

    /** 「一级>二级>三级」功能路径长度上限(字) */
    private static final int MAX_FEATURE_PATH_LEN = 40;

    /** 版本整体内容「功能描述」摘要长度上限(字) */
    private static final int MAX_SCOPE_DESC_LEN = 70;

    /** 单版本「整体内容描述素材」主题数上限，控制返回体 token */
    private static final int MAX_SCOPE_DESC_ITEMS = 6;

    /** 每个主题下保留的功能路径条目数上限（同一路径只取信息量最大的一条描述） */
    private static final int MAX_SCOPE_ITEMS_PER_THEME = 2;

    /**
     * 获取按月份聚焦的项目进度汇总
     *
     * @param month 统计月份(yyyy-MM)，为空时取当前月
     * @return 紧凑的进度汇总视图
     */
    public ProjectProgressVO getMonthlyProgress(String month) {
        YearMonth ym = parseMonth(month);
        LocalDate monthStart = ym.atDay(1);
        LocalDate monthEnd = ym.atEndOfMonth();
        Date monthStartDt = java.sql.Date.valueOf(monthStart);
        Date monthEndDt = java.sql.Date.valueOf(monthEnd);
        Date now = new Date();

        // 1) 拉取全部迭代的管理周期[startDate,endDate]，圈定"周期落到本月"的版本
        //    规则：迭代周期 [startDate,endDate] 与本月 [monthStart,monthEnd] 存在交集即纳入
        List<PmIteration> allIterations = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .select(PmIteration::getId, PmIteration::getName, PmIteration::getCode,
                                PmIteration::getStatus, PmIteration::getStartDate, PmIteration::getEndDate)
                        .eq(PmIteration::getDelFlag, 0));
        Set<String> monthIterationIds = new HashSet<>();
        List<PmIteration> monthIterations = new ArrayList<>();
        for (PmIteration it : allIterations) {
            if (it.getStartDate() == null) {
                continue; // 连开始日期都没有，无法判定是否落到本月，跳过
            }
            Date s = it.getStartDate();
            Date e = it.getEndDate();
            boolean overlaps;
            if (e == null) {
                // 未设结束日期(进行中/规划中)：只要开始日期不晚于本月末，即视为本月活跃项目
                overlaps = !s.after(monthEndDt);
            } else {
                // 管理周期 [startDate,endDate] 与本月 [monthStart,monthEnd] 存在交集即纳入
                overlaps = !s.after(monthEndDt) && !e.before(monthStartDt);
            }
            if (overlaps) {
                monthIterationIds.add(it.getId());
                monthIterations.add(it);
            }
        }

        // 2) 投影查询需求，仅保留"本月版本"下的需求，杜绝全量历史需求混入
        List<PmRequirement> allReqs = requirementMapper.selectList(
                new LambdaQueryWrapper<PmRequirement>()
                        .select(PmRequirement::getId, PmRequirement::getIterationId,
                                PmRequirement::getStatus, PmRequirement::getWorkload)
                        .eq(PmRequirement::getDelFlag, 0));
        List<PmRequirement> reqs = allReqs.stream()
                .filter(r -> r.getIterationId() != null && monthIterationIds.contains(r.getIterationId()))
                .collect(Collectors.toList());
        // 需求表已无 dev_end_date：计划完成日由排期明细 MAX 聚合回填到纯传输字段
        fillScheduleEndDate(reqs);

        // 状态字典：value -> label（按字典顺序保证输出稳定）
        Map<String, String> statusLabel = new LinkedHashMap<>();
        for (var item : pmDictService.items(PmDictCodes.REQUIREMENT_STATUS)) {
            statusLabel.put(String.valueOf(item.getDictValue()), item.getDictLabel());
        }

        // 状态分布 + 总工时 + 本月交付 + 逾期（均只统计本月版本下的需求）
        Map<String, Integer> statusDistribution = new LinkedHashMap<>();
        BigDecimal totalWorkload = BigDecimal.ZERO;
        int monthlyDeliveries = 0;
        int overdueRequirements = 0;
        for (PmRequirement r : reqs) {
            String label = statusLabel.getOrDefault(r.getStatus(), r.getStatus());
            statusDistribution.merge(label, 1, Integer::sum);
            if (r.getWorkload() != null) {
                totalWorkload = totalWorkload.add(r.getWorkload());
            }
            Date end = r.getDevEndDate();
            if (end != null) {
                if (!end.before(monthStartDt) && !end.after(monthEndDt)) {
                    monthlyDeliveries++;
                }
                // 与前端 StatSummary/isScheduleOverdue 同口径：
                // "已过研发结束时间仍未交付"——post(待转测/测试中/验收中/已上线) 与
                // terminal(已取消) 均视为已交付/终止，不算超时；结束日当天到期即预警。
                if (isScheduleOverdueLikeUi(r, now)) {
                    overdueRequirements++;
                }
            }
        }

        // 各"本月版本"进度
        List<ProjectProgressVO.IterationProgress> iterationVOs = new ArrayList<>();
        for (PmIteration it : monthIterations) {
            List<PmRequirement> inIter = reqs.stream()
                    .filter(r -> it.getId().equals(r.getIterationId()))
                    .collect(Collectors.toList());
            int total = inIter.size();
            int done = (int) inIter.stream()
                    .filter(r -> {
                        Integer p = pmDictService.statusProgress(r.getStatus());
                        return p != null && p >= 100;
                    })
                    .count();
            double rate = total == 0 ? 0d : Math.round((double) done / total * 100.0) / 100.0;
            iterationVOs.add(new ProjectProgressVO.IterationProgress()
                    .setId(it.getId())
                    .setName(it.getName())
                    .setStatus(statusLabel.getOrDefault(it.getStatus(), it.getStatus()))
                    .setRequirementTotal(total)
                    .setRequirementDone(done)
                    .setCompletionRate(rate));
        }

        return new ProjectProgressVO()
                .setMonth(ym.format(DateTimeFormatter.ofPattern("yyyy-MM")))
                .setGeneratedAt(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(now))
                .setIncludedIterationCount(monthIterations.size())
                .setTotalRequirements(reqs.size())
                .setStatusDistribution(statusDistribution)
                .setMonthlyDeliveries(monthlyDeliveries)
                .setOverdueRequirements(overdueRequirements)
                .setTotalWorkload(totalWorkload)
                .setIterations(iterationVOs);
    }

    /**
     * 获取本周(周一~周日, 北京时间)项目周报汇总。
     * 结构口径与归纳素材口径严格分离，供 AI 分别写"本周主要工作"与"主要包括"：
     * 1) weekCompletedFeatures / weekOngoingFeatures：仅来自 pm_dev_schedule 落在[本周一,本周日]的排期需求，
     *    用于判定"本周有无排期/是否转测"及结构，不再作为正文的功能点清单；
     * 2) weekFeatures[].featurePath + description：本周排期需求的「一级>二级>三级功能路径 + 功能描述摘要」，供 AI 归纳"本周主要工作"；
     * 3) scopeThemes：该版本全部需求按模块·一级功能聚合的内容主题(不限本周排期)；
     * 4) scopeDescriptions：该版本全部需求按主题分组、再按功能路径聚合的「功能路径 + 功能描述」，供 AI 归纳"主要包括"。
     * 返回各迭代版本进度 + 进行中需求明细(进度<100%, 上限150) + 下周计划, 从源头压低 token 消耗。
     *
     * @return 紧凑的周报视图
     */
    public WeeklyReportVO weeklyReport() {
        ZoneId zone = ZoneId.of("Asia/Shanghai");
        LocalDate today = LocalDate.now(zone);
        int dow = today.getDayOfWeek().getValue(); // 1=周一
        LocalDate weekStart = today.minusDays(dow - 1);
        LocalDate weekEnd = weekStart.plusDays(6);
        Date now = new Date();

        // 单次投影查询：只取周报所需列，排除 PRD 文本/人员大字段
        List<PmRequirement> reqs = requirementMapper.selectList(
                new LambdaQueryWrapper<PmRequirement>()
                        .select(PmRequirement::getId, PmRequirement::getIterationId,
                                PmRequirement::getStatus,
                                PmRequirement::getDevProgress, PmRequirement::getWorkload,
                                PmRequirement::getModule, PmRequirement::getLevel1Feature,
                                PmRequirement::getLevel2Feature, PmRequirement::getLevel3Feature,
                                PmRequirement::getFeatureDescription)
                        .eq(PmRequirement::getDelFlag, 0));
        fillScheduleEndDate(reqs);

        Map<String, String> statusLabel = new LinkedHashMap<>();
        for (var item : pmDictService.items(PmDictCodes.REQUIREMENT_STATUS)) {
            statusLabel.put(String.valueOf(item.getDictValue()), item.getDictLabel());
        }

        // 圈定"管理周期覆盖本周或下周"的版本(与月度进度口径对齐：版本周期落入统计窗口即纳入)；
        // 无开始日期 / 周期与 [本周一,下周日] 无交集的版本一律排除，避免历史已发布版本、过期需求混入周报。
        Date weekStartDt = java.sql.Date.valueOf(weekStart);
        Date nextWeekEndDt = java.sql.Date.valueOf(weekEnd.plusDays(7)); // 下周日 = 本周日 + 7
        List<PmIteration> iterations = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .select(PmIteration::getId, PmIteration::getName, PmIteration::getCode,
                                PmIteration::getStatus, PmIteration::getStartDate, PmIteration::getEndDate)
                        .eq(PmIteration::getDelFlag, 0));
        Set<String> weekIterIds = new HashSet<>();
        List<PmIteration> weekIterations = new ArrayList<>();
        for (PmIteration it : iterations) {
            if (it.getStartDate() == null) {
                continue; // 无开始日期无法判定周期，跳过
            }
            Date s = it.getStartDate();
            Date e = it.getEndDate();
            boolean overlaps;
            if (e == null) {
                // 进行中/规划中(无结束日期)：开始不晚于下周末即视为本周/下周活跃项目
                overlaps = !s.after(nextWeekEndDt);
            } else {
                // 管理周期 [startDate,endDate] 与窗口 [本周一,下周日] 存在交集即纳入
                overlaps = !s.after(nextWeekEndDt) && !e.before(weekStartDt);
            }
            if (overlaps) {
                weekIterIds.add(it.getId());
                weekIterations.add(it);
            }
        }

        // 需求只保留圈定版本(无版本归属/已删除版本的需求无管理周期，无法判定落入本周/下周，与月报口径一致不纳入)
        reqs = reqs.stream()
                .filter(r -> r.getIterationId() != null && weekIterIds.contains(r.getIterationId()))
                .collect(Collectors.toList());

        // 本周排期：取排期计划表(pm_dev_schedule)中落在[本周一,本周日]的行，按需求聚合。
        // 仅作为"本周工作"的事实依据：已在本周前完成(排期结束日<本周一)的需求不会出现，从而自然排除历史工作。
        Map<String, List<PmDevSchedule>> schedByReq = buildWeekScheduleMap(reqs, weekStartDt,
                java.sql.Date.valueOf(weekEnd));

        List<WeeklyReportVO.IterationWeekly> iterVOs = new ArrayList<>();
        List<WeeklyReportVO.RequirementBrief> active = new ArrayList<>();
        BigDecimal totalActiveWorkload = BigDecimal.ZERO;
        for (PmIteration it : weekIterations) {
            List<PmRequirement> inIter = reqs.stream()
                    .filter(r -> it.getId().equals(r.getIterationId()))
                    .collect(Collectors.toList());
            int total = inIter.size();
            int done = 0;
            int transferred = 0;
            // 本周该版本下被排期的功能点(按需求聚合)：只统计本周有排期行的需求，一条需求=一个功能点
            List<WeeklyReportVO.WeekFeature> weekFeatures = new ArrayList<>();
            // 「本周主要完成 / 本周主要推进」两个口径都只来自 pm_dev_schedule 落在本周的排期需求，
            // 由后端直接分组，避免 AI 自行判断状态把"待评审"写成"已完成"。
            LinkedHashSet<String> weekCompleted = new LinkedHashSet<>();
            LinkedHashSet<String> weekOngoing = new LinkedHashSet<>();
            BigDecimal weekWorkload = BigDecimal.ZERO;
            for (PmRequirement r : inIter) {
                int prog = progressOf(r);
                if (prog >= 100) {
                    done++;
                }
                if (isTransferredToTest(r)) {
                    transferred++;
                }
                if (prog < 100) {
                    active.add(buildBrief(r, it, statusLabel, prog));
                    if (r.getWorkload() != null) {
                        totalActiveWorkload = totalActiveWorkload.add(r.getWorkload());
                    }
                }
                // 本周排期功能点：该需求本周有排期行才纳入
                List<PmDevSchedule> rows = schedByReq.get(r.getId());
                if (rows != null && !rows.isEmpty()) {
                    BigDecimal w = rows.stream().map(PmDevSchedule::getWorkload)
                            .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add);
                    weekWorkload = weekWorkload.add(w);
                    String fname = featureName(r);
                    weekFeatures.add(new WeeklyReportVO.WeekFeature()
                            .setFeatureName(fname)
                            .setFeaturePath(featurePath(r))
                            .setDescription(cleanDescription(r.getFeatureDescription(), MAX_WEEK_DESC_LEN))
                            .setTransferredToTest(isTransferredToTest(r))
                            .setProgress(prog));
                    boolean finished = prog >= 100 || isTransferredToTest(r);
                    if (finished) {
                        if (weekCompleted.size() < MAX_WEEK_FEATURES) {
                            weekCompleted.add(fname);
                        }
                    } else if (weekOngoing.size() < MAX_WEEK_FEATURES) {
                        weekOngoing.add(fname);
                    }
                }
            }
            // 本周功能点按出现顺序保留——每条现带功能描述摘要(最多180字), 为控制 token 单版本上限 24 个
            final int MAX_FEAT = 24;
            if (weekFeatures.size() > MAX_FEAT) {
                weekFeatures = new ArrayList<>(weekFeatures.subList(0, MAX_FEAT));
            }
            // 「主要包括」用的是整个版本的内容(全部需求按模块·一级功能聚合), 与本周排期无关，
            // 避免周报里出现"本周主要完成X，主要包括X"这种同义反复。
            List<String> scopeThemes = buildScopeThemes(inIter);
            // 「主要包括」的归纳素材：按主题取功能描述代表，让 AI 依据"做了什么"归纳方向，
            // 而不是把 scopeThemes 的 模块·一级功能 去掉点号后罗列一遍
            List<String> scopeDescriptions = buildScopeDescriptions(inIter);
            double rate = total == 0 ? 0d : Math.round((double) done / total * 100.0) / 100.0;
            iterVOs.add(new WeeklyReportVO.IterationWeekly()
                    .setId(it.getId())
                    .setName(it.getName())
                    .setCode(it.getCode())
                    .setStatus(statusLabel.getOrDefault(it.getStatus(), it.getStatus()))
                    .setRequirementTotal(total)
                    .setRequirementDone(done)
                    .setTransferredToTest(transferred)
                    .setCompletionRate(rate)
                    .setStartDate(fmtDate(it.getStartDate()))
                    .setEndDate(fmtDate(it.getEndDate()))
                    .setWeekFeatures(weekFeatures)
                    .setWeekCompletedFeatures(new ArrayList<>(weekCompleted))
                    .setWeekOngoingFeatures(new ArrayList<>(weekOngoing))
                    .setScopeThemes(scopeThemes)
                    .setScopeDescriptions(scopeDescriptions)
                    .setWeekWorkload(weekWorkload));
        }

        // 进行中需求按计划完成日期升序(最紧急在前), 上限 150 条, 防止 token 爆炸
        final int MAX_ACTIVE = 150;
        active.sort((a, b) -> {
            if (a.getPlanEndDate() == null && b.getPlanEndDate() == null) return 0;
            if (a.getPlanEndDate() == null) return 1;
            if (b.getPlanEndDate() == null) return -1;
            return a.getPlanEndDate().compareTo(b.getPlanEndDate());
        });
        if (active.size() > MAX_ACTIVE) {
            active = new ArrayList<>(active.subList(0, MAX_ACTIVE));
        }

        // 下周计划：由"未结束(非终止阶段)且完成率<100%"的迭代推导(保证本周工作涉及的版本下周仍会列出)
        List<String> nextWeekPlan = new ArrayList<>();
        for (WeeklyReportVO.IterationWeekly it : iterVOs) {
            String phase = pmDictService.statusPhase(it.getStatus());
            boolean terminal = PmDictCodes.PHASE_TERMINAL.equals(phase);
            if (!terminal && it.getCompletionRate() < 1.0) {
                String label = (it.getCode() != null && !it.getCode().isEmpty()) ? it.getCode() : it.getName();
                nextWeekPlan.add("开展" + label + "相关需求开发工作");
            }
        }

        // 下周工作正文由后端按固定汉字编号拼成成品句，直接交给 AI 照抄。
        // 曾把「一是/二是」的简写交给模型自行编号，结果模型把斜杠当成条目分隔符，
        // 输出成 "一是开展A/开展B/开展C"；从源头拼好可彻底消除这类格式漂移。
        StringBuilder nextWeekText = new StringBuilder("研发方面，");
        if (nextWeekPlan.isEmpty()) {
            nextWeekText.append("暂无明确下周计划。");
        } else {
            String[] numerals = {"一", "二", "三", "四", "五", "六", "七", "八", "九", "十",
                    "十一", "十二", "十三", "十四", "十五", "十六", "十七", "十八", "十九", "二十"};
            for (int i = 0; i < nextWeekPlan.size(); i++) {
                if (i > 0) {
                    nextWeekText.append("；");
                }
                String no = i < numerals.length ? numerals[i] : String.valueOf(i + 1);
                nextWeekText.append(no).append("是").append(nextWeekPlan.get(i));
            }
            nextWeekText.append("。");
        }

        return new WeeklyReportVO()
                .setWeekStart(weekStart.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                .setWeekEnd(weekEnd.format(DateTimeFormatter.ofPattern("yyyy-MM-dd")))
                .setGeneratedAt(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(now))
                .setIterations(iterVOs)
                .setActiveRequirements(active)
                .setNextWeekPlan(nextWeekPlan)
                .setNextWeekPlanText(nextWeekText.toString())
                .setWorkload(new WeeklyReportVO.WorkloadSummary()
                        .setTotalPersonDays(totalActiveWorkload)
                        .setActiveRequirementCount(active.size()));
    }

    /**
     * 构建"本周排期"映射：取排期计划表(pm_dev_schedule)中落在[本周一,本周日]的行，按需求ID聚合。
     * 只统计本周实际排了期的工作，已在本周前完成(排期结束日<本周一)的需求不会出现，从而自然排除历史工作。
     */
    private Map<String, List<PmDevSchedule>> buildWeekScheduleMap(List<PmRequirement> reqs,
                                                                 Date weekStartDt, Date weekEndDt) {
        List<String> reqIds = reqs.stream().map(PmRequirement::getId)
                .filter(Objects::nonNull).collect(Collectors.toList());
        if (reqIds.isEmpty()) {
            return Map.of();
        }
        List<PmDevSchedule> schedules = devScheduleMapper.selectList(
                new LambdaQueryWrapper<PmDevSchedule>()
                        .select(PmDevSchedule::getReqId, PmDevSchedule::getWorkload,
                                PmDevSchedule::getDevStartDate, PmDevSchedule::getDevEndDate)
                        .in(PmDevSchedule::getReqId, reqIds)
                        .le(PmDevSchedule::getDevStartDate, weekEndDt)
                        .ge(PmDevSchedule::getDevEndDate, weekStartDt));
        return schedules.stream()
                .filter(s -> s.getReqId() != null)
                .collect(Collectors.groupingBy(PmDevSchedule::getReqId));
    }

    /**
     * pm_requirement 已删除 dev_end_date 列：统计所需的「计划完成日」由 pm_dev_schedule
     * 按 req_id 取 MAX(dev_end_date)，回填到 PmRequirement 的纯传输字段
     * ({@code @TableField(exist = false)})，与列表接口 SCHEDULE_RANGE_COLUMNS 口径一致。
     * 一次查询覆盖本批全部需求，避免逐条子查询。
     */
    private void fillScheduleEndDate(List<PmRequirement> reqs) {
        if (reqs == null || reqs.isEmpty()) {
            return;
        }
        Map<String, Date> maxEndByReq = new HashMap<>();
        List<PmDevSchedule> rows = devScheduleMapper.selectList(
                new LambdaQueryWrapper<PmDevSchedule>()
                        .select(PmDevSchedule::getReqId, PmDevSchedule::getDevEndDate)
                        .isNotNull(PmDevSchedule::getDevEndDate));
        for (PmDevSchedule row : rows) {
            if (row.getReqId() == null || row.getDevEndDate() == null) {
                continue;
            }
            maxEndByReq.merge(row.getReqId(), row.getDevEndDate(),
                    (a, b) -> a.compareTo(b) >= 0 ? a : b);
        }
        reqs.forEach(r -> r.setDevEndDate(maxEndByReq.get(r.getId())));
    }

    /**
     * 超时判定——与前端 StatSummary 卡片 / RequirementTable 行高亮的 isScheduleOverdue 完全同口径：
     * 1) 研发结束日为空不预警；2) 状态处于 post(待转测/测试中/验收中/已上线) 或 terminal(已取消)
     * 视为已交付/终止不预警；3) 结束日 <= 今天(当天到期即预警)。
     * 用字典 phase 而非硬编码状态名/进度值，保证前后端随字典配置同步。
     */
    private boolean isScheduleOverdueLikeUi(PmRequirement r, Date now) {
        Date end = r.getDevEndDate();
        if (end == null) {
            return false;
        }
        String phase = pmDictService.statusPhase(r.getStatus());
        if (PmDictCodes.PHASE_POST.equals(phase) || PmDictCodes.PHASE_TERMINAL.equals(phase)) {
            return false;
        }
        // 忽略时分秒，按自然日比较：end 的 00:00:00 <= 今天的 00:00:00 即到期(含今天)
        LocalDate endDate = toLocalDate(end);
        LocalDate today = toLocalDate(now);
        return !endDate.isAfter(today);
    }

    private int progressOf(PmRequirement r) {
        if (r.getDevProgress() != null) {
            return r.getDevProgress();
        }
        Integer p = pmDictService.statusProgress(r.getStatus());
        return p != null ? p : 0;
    }

    private boolean isTransferredToTest(PmRequirement r) {
        return PmDictCodes.PHASE_POST.equals(pmDictService.statusPhase(r.getStatus()));
    }

    private WeeklyReportVO.RequirementBrief buildBrief(PmRequirement r, PmIteration it,
                                                      Map<String, String> statusLabel, int prog) {
        String planEnd = r.getDevEndDate() != null
                ? new java.text.SimpleDateFormat("yyyy-MM-dd").format(r.getDevEndDate()) : null;
        String iterName = it != null ? it.getName() : "未分配版本";
        String iterCode = it != null ? it.getCode() : "";
        return new WeeklyReportVO.RequirementBrief()
                .setName(reqName(r))
                .setIterationName(iterName)
                .setIterationCode(iterCode)
                .setStatus(statusLabel.getOrDefault(r.getStatus(), r.getStatus()))
                .setProgress(prog)
                .setTransferredToTest(isTransferredToTest(r))
                .setPlanEndDate(planEnd);
    }

    private String reqName(PmRequirement r) {
        List<String> parts = new ArrayList<>();
        if (r.getModule() != null && !r.getModule().trim().isEmpty()) {
            parts.add(r.getModule().trim());
        }
        Stream.of(r.getLevel1Feature(), r.getLevel2Feature(), r.getLevel3Feature())
                .filter(f -> f != null && !f.trim().isEmpty())
                .forEach(f -> parts.add(f.trim()));
        String base = String.join("/", parts);
        if (r.getFeatureDescription() != null && !r.getFeatureDescription().trim().isEmpty()) {
            String desc = r.getFeatureDescription().trim();
            desc = desc.length() > 40 ? desc.substring(0, 40) + "…" : desc;
            base = base.isEmpty() ? desc : base + " - " + desc;
        }
        return base.isEmpty() ? "(未命名需求)" : base;
    }

    /**
     * 取"去噪短功能名"：优先取最具体的功能点层级(三级→二级→一级)，再退到功能描述、模块。
     * 会剔除数据里的 "/" 等纯符号占位段与 "新增/修改" 等纯动作词，并去掉 "--163定制" 尾部噪声，
     * 避免周报出现 "竞赛保障、/、我的项目" 这类脏值。
     */
    private static final java.util.Set<String> GENERIC_ACTION =
            java.util.Set.of("新增", "修改", "优化", "调整", "完善", "修复", "删除", "配置", "查询", "列表");
    private String featureName(PmRequirement r) {
        String[] levels = {r.getLevel3Feature(), r.getLevel2Feature(), r.getLevel1Feature()};
        for (String lv : levels) {
            String s = cleanFeatureSegment(lv);
            if (s != null) {
                return s;
            }
        }
        String desc = cleanFeatureSegment(r.getFeatureDescription());
        if (desc != null) {
            return desc.length() > 40 ? desc.substring(0, 40) + "…" : desc;
        }
        String module = cleanFeatureSegment(r.getModule());
        return module != null ? module : "(未命名功能)";
    }

    /**
     * 版本整体内容主题：由该版本【全部需求】(不限本周排期)按「模块·一级功能」聚合，
     * 按覆盖需求数降序取前 MAX_SCOPE_THEMES 个。供 AI 归纳"主要包括"，
     * 与"本周主要完成"(仅本周排期需求)严格区分，避免两句罗列同一批功能点。
     */
    private List<String> buildScopeThemes(List<PmRequirement> inIter) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (PmRequirement r : inIter) {
            String theme = themeKey(r);
            if (theme != null) {
                counts.merge(theme, 1, Integer::sum);
            }
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .limit(MAX_SCOPE_THEMES)
                .map(e -> {
                    String t = e.getKey();
                    return t.length() > 24 ? t.substring(0, 24) + "…" : t;
                })
                .collect(Collectors.toList());
    }

    /**
     * 「主要包括」的归纳素材：按「模块·一级功能」主题分组，每组再按
     * 「一级&gt;二级&gt;三级」功能路径去重（同路径取信息量最大的一条描述），
     * 取前 MAX_SCOPE_ITEMS_PER_THEME 条，格式
     * "主题｜功能路径：描述摘要；功能路径：描述摘要…"。
     * 这样 AI 同时拿到**功能层级结构**与**实际做了什么**，才能归纳出方向，
     * 而不是把 theme / 短名去掉符号后罗列。
     */
    private List<String> buildScopeDescriptions(List<PmRequirement> inIter) {
        Map<String, Integer> counts = new LinkedHashMap<>();
        // 主题 -> (功能路径 -> 该路径下信息量最大的功能描述摘要)
        Map<String, Map<String, String>> descByPath = new LinkedHashMap<>();
        for (PmRequirement r : inIter) {
            String theme = themeKey(r);
            if (theme == null) {
                continue;
            }
            counts.merge(theme, 1, Integer::sum);
            String desc = cleanDescription(r.getFeatureDescription(), MAX_SCOPE_DESC_LEN);
            if (desc.isEmpty()) {
                continue;
            }
            descByPath.computeIfAbsent(theme, k -> new LinkedHashMap<>())
                    .merge(featurePath(r), desc, (a, b) -> a.length() >= b.length() ? a : b);
        }
        return counts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed())
                .map(Map.Entry::getKey)
                .filter(t -> descByPath.containsKey(t) && !descByPath.get(t).isEmpty())
                .limit(MAX_SCOPE_DESC_ITEMS)
                .map(t -> {
                    String body = descByPath.get(t).entrySet().stream()
                            .limit(MAX_SCOPE_ITEMS_PER_THEME)
                            .map(e -> e.getKey().isEmpty() ? e.getValue() : e.getKey() + "：" + e.getValue())
                            .collect(Collectors.joining("；"));
                    return t + "｜" + body;
                })
                .collect(Collectors.toList());
    }

    /**
     * 功能路径「一级&gt;二级&gt;三级」：逐级去噪（跳过 "/" 占位、纯动作词、--数字定制 噪声），
     * 相邻重复层级去重。供 AI 归纳时判断能力归属，用 "&gt;" 而非 "/" 连接，
     * 避免与数据里本身含斜杠的二级功能名（如 "应用/智能体/模型监控日志"）混淆。
     */
    private String featurePath(PmRequirement r) {
        List<String> segs = new ArrayList<>();
        for (String lv : new String[]{r.getLevel1Feature(), r.getLevel2Feature(), r.getLevel3Feature()}) {
            String s = cleanFeatureSegment(lv);
            if (s != null && (segs.isEmpty() || !s.equals(segs.get(segs.size() - 1)))) {
                segs.add(s);
            }
        }
        if (segs.isEmpty()) {
            return "";
        }
        String path = String.join(">", segs);
        return path.length() > MAX_FEATURE_PATH_LEN
                ? path.substring(0, MAX_FEATURE_PATH_LEN) + "…" : path;
    }

    /** 主题键：模块·一级功能（与 buildScopeThemes 共用，保证两套口径顺序一致） */
    private String themeKey(PmRequirement r) {
        String module = cleanFeatureSegment(r.getModule());
        String level = firstValidLevel(r.getLevel1Feature(), r.getLevel2Feature(), r.getLevel3Feature());
        if (module != null && level != null && !module.equals(level)) {
            return module + "·" + level;
        }
        return module != null ? module : level;
    }

    /**
     * 功能描述清洗：压平真实换行与字面 "\n"、压缩连续空白，再按 maxLen 截断。
     * 保留 "1. / 1.1" 等条目编号（AI 归纳时可自行忽略），不强行剥离以免误伤
     * "1.3.8版本""30个字符" 这类内容中的数字。
     */
    private String cleanDescription(String raw, int maxLen) {
        if (raw == null) {
            return "";
        }
        String s = raw.replace("\\n", " ").replace('\n', ' ').replace('\r', ' ')
                .replaceAll("[\\t\\u00A0]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
        if (s.isEmpty()) {
            return "";
        }
        return s.length() > maxLen ? s.substring(0, maxLen) + "…" : s;
    }

    /** 取第一个有效层级(一级→二级→三级)：某级的 "/" 占位会自动跳过并降级取下一层 */
    private String firstValidLevel(String... levels) {
        for (String lv : levels) {
            String s = cleanFeatureSegment(lv);
            if (s != null) {
                return s;
            }
        }
        return null;
    }

    private String cleanFeatureSegment(String s) {
        if (s == null) {
            return null;
        }
        // 去掉尾部 --数字定制 噪声(数据里常见 "负载感知路由--163定制")
        s = s.replaceAll("--\\d*定制\\s*$", "").trim();
        if (s.isEmpty()) {
            return null;
        }
        // 库里 level2/level3 大量用 "/" "-" 等纯符号占位；纯动作词也不是功能名，一律丢弃
        if (s.matches("[^\\p{L}\\p{N}]+") || GENERIC_ACTION.contains(s)) {
            return null;
        }
        return s;
    }

    // =====================================================================
    // 以下为扩展汇总工具（供 AI 出人员负载 / 版本健康度 / 逾期明细 / 交付趋势 /
    // 排期质量 / 需求结构 六类报告）。统一口径：
    //  - 需求范围 = 非归档版本下的需求（与界面"全部版本汇总"一致），无归属需求也纳入；
    //  - 排期结束日由 fillScheduleEndDate 回填（需求表已无 dev_end_date 列）；
    //  - 状态阶段/完成度一律走 pmDictService，不硬编码进度值；
    //  - 全部走投影查询 + Java 聚合，不返回明细大字段。
    // =====================================================================

    /** 非归档版本ID集合；无归档版本时返回空集（调用方据此不做 NOT IN 过滤） */
    private Set<String> archivedIterationIds() {
        List<PmIteration> archived = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .select(PmIteration::getId)
                        .eq(PmIteration::getStatus, ARCHIVED_STATUS)
                        .eq(PmIteration::getDelFlag, 0));
        return archived.stream().map(PmIteration::getId)
                .filter(Objects::nonNull).collect(Collectors.toSet());
    }

    /**
     * 加载"活跃范围"需求（非归档版本 + 无归属），投影只取聚合所需列。
     */
    private List<PmRequirement> loadActiveRequirements(Set<String> archivedIds) {
        LambdaQueryWrapper<PmRequirement> q = new LambdaQueryWrapper<PmRequirement>()
                // 注意：devStartDate/devEndDate 是 @TableField(exist=false) 的关联聚合传输字段，
                // 不能写进 LambdaQueryWrapper.select (无 lambda 列缓存会报错)；结束日由 fillScheduleEndDate 回填。
                .select(PmRequirement::getId, PmRequirement::getReqNo, PmRequirement::getIterationId,
                        PmRequirement::getModule, PmRequirement::getLevel1Feature,
                        PmRequirement::getLevel2Feature, PmRequirement::getLevel3Feature,
                        PmRequirement::getStatus, PmRequirement::getPriority,
                        PmRequirement::getWorkload, PmRequirement::getDevProgress,
                        PmRequirement::getTestNodeDate,
                        PmRequirement::getRequestDate, PmRequirement::getReviewDate,
                        PmRequirement::getChangeDate, PmRequirement::getChangeContent)
                .eq(PmRequirement::getDelFlag, 0);
        if (!archivedIds.isEmpty()) {
            q.and(w -> w.notIn(PmRequirement::getIterationId, archivedIds)
                    .or().isNull(PmRequirement::getIterationId)
                    .or().eq(PmRequirement::getIterationId, ""));
        }
        return requirementMapper.selectList(q);
    }

    /**
     * Date -> LocalDate。注意：java.sql.Date 重写了 toInstant() 会抛 UnsupportedOperationException，
     * 而 MyBatis 映射/parseDateStart 都可能产出 java.sql.Date，故统一走 getTime() 转 java.util.Date，
     * 全服务禁止直接 d.toInstant()。
     */
    private LocalDate toLocalDate(Date d) {
        return new java.util.Date(d.getTime()).toInstant().atZone(ZoneId.systemDefault()).toLocalDate();
    }

    private String fmtDate(Date d) {
        return d == null ? null : toLocalDate(d).format(DATE_FMT);
    }

    /** 1. 人员工时与负载：按人员聚合排期明细，识别过载/空闲 */
    public WorkloadByPersonVO workloadByPerson(String month, String startDate, String endDate) {
        // 按月统计：日期范围取该月月初~月末；否则用传入的 startDate/endDate
        String rangeStart = startDate;
        String rangeEnd = endDate;
        if (month != null && !month.isBlank()) {
            YearMonth ym = parseMonth(month);
            rangeStart = ym.atDay(1).format(DATE_FMT);
            rangeEnd = ym.atEndOfMonth().format(DATE_FMT);
        }
        Date start = parseDateStart(rangeStart);
        Date end = parseDateEnd(rangeEnd);
        LambdaQueryWrapper<PmDevSchedule> q = new LambdaQueryWrapper<PmDevSchedule>()
                .select(PmDevSchedule::getPersonName, PmDevSchedule::getPersonId,
                        PmDevSchedule::getDevRole, PmDevSchedule::getWorkload,
                        PmDevSchedule::getReqId, PmDevSchedule::getDevStartDate, PmDevSchedule::getDevEndDate)
                .isNotNull(PmDevSchedule::getPersonName);
        if (start != null) q.ge(PmDevSchedule::getDevEndDate, start);
        if (end != null) q.le(PmDevSchedule::getDevStartDate, end);
        List<PmDevSchedule> rows = devScheduleMapper.selectList(q);

        // 归档版本过滤：仅"非月度"统计时排除。按月看真实负载时，本月执行的任务即使归属版本
        // 已归档也必须算进来，否则会把已归档的本月工作抹掉，导致人员负载被低估、显得分配不均。
        if (month == null || month.isBlank()) {
            Set<String> archivedIds = archivedIterationIds();
            Set<String> archivedReqIds = archivedIds.isEmpty() ? Set.of()
                    : requirementMapper.selectList(new LambdaQueryWrapper<PmRequirement>()
                            .select(PmRequirement::getId).in(PmRequirement::getIterationId, archivedIds))
                            .stream().map(PmRequirement::getId).collect(Collectors.toSet());
            rows = rows.stream().filter(r -> r.getReqId() == null || !archivedReqIds.contains(r.getReqId()))
                    .collect(Collectors.toList());
        }

        Map<String, WorkloadByPersonVO.PersonLoad> byPerson = new LinkedHashMap<>();
        Map<String, BigDecimal> byRole = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        // 按月统计时，跨月任务按"落在统计区间内的工作日 / 区间内总工作日"分摊工时，
        // 避免整条工时被同时算进首尾两个月（重复计算）。
        boolean prorate = month != null && !month.isBlank();
        ScheduleConfigDTO config = prorate ? scheduleConfigService.getConfigData() : null;
        for (PmDevSchedule r : rows) {
            String name = r.getPersonName().trim();
            if (name.isEmpty()) continue;
            BigDecimal w = r.getWorkload() == null ? BigDecimal.ZERO : r.getWorkload();
            if (prorate && w.compareTo(BigDecimal.ZERO) > 0) {
                w = prorateWorkload(r, w, start, end, config);
            }
            WorkloadByPersonVO.PersonLoad pl = byPerson.computeIfAbsent(name, k ->
                    new WorkloadByPersonVO.PersonLoad().setName(k).setWorkload(BigDecimal.ZERO)
                            .setFrontendWorkload(BigDecimal.ZERO).setBackendWorkload(BigDecimal.ZERO));
            pl.setWorkload(pl.getWorkload().add(w));
            pl.setTaskCount(pl.getTaskCount() + 1);
            if ("frontend".equals(r.getDevRole())) {
                pl.setFrontendWorkload(pl.getFrontendWorkload().add(w));
                byRole.merge("前端", w, BigDecimal::add);
            } else if ("backend".equals(r.getDevRole())) {
                pl.setBackendWorkload(pl.getBackendWorkload().add(w));
                byRole.merge("后端", w, BigDecimal::add);
            } else {
                byRole.merge("测试", w, BigDecimal::add);
            }
            total = total.add(w);
        }
        // 负载分级：以人均工时为基准，>1.3倍=overloaded，<0.5倍=idle
        BigDecimal avg = byPerson.isEmpty() ? BigDecimal.ZERO
                : total.divide(BigDecimal.valueOf(byPerson.size()), 2, java.math.RoundingMode.HALF_UP);
        final BigDecimal avgRef = avg;
        List<WorkloadByPersonVO.PersonLoad> persons = byPerson.values().stream()
                .sorted((a, b) -> b.getWorkload().compareTo(a.getWorkload()))
                .peek(p -> {
                    BigDecimal hi = avgRef.multiply(new BigDecimal("1.3"));
                    BigDecimal lo = avgRef.multiply(new BigDecimal("0.5"));
                    p.setLoadLevel(p.getWorkload().compareTo(hi) > 0 ? "overloaded"
                            : p.getWorkload().compareTo(lo) < 0 ? "idle" : "normal");
                })
                .collect(Collectors.toList());
        return new WorkloadByPersonVO()
                .setMonth(month == null || month.isBlank() ? null : month)
                .setStartDate(rangeStart).setEndDate(rangeEnd).setGeneratedAt(nowText())
                .setPersonCount(persons.size()).setTotalWorkload(total).setAvgWorkload(avg)
                .setWorkloadByRole(byRole).setPersons(persons);
    }

    /**
     * 跨月任务工时分摊：按排期区间内的工作日逐日统计，落在统计区间[start,end]内的工作日数
     * 占区间内总工作日数的比例，乘以整条工时。非工作日(周末/跳过日/节假日)不计入分母，
     * 调休补班日计入——与排期引擎 ScheduleDateUtils 同一套日历规则。
     * 例：#2379 5人天 10-29~11-25(28天含周末)，按工作日比例分摊到10月/11月。
     */
    private BigDecimal prorateWorkload(PmDevSchedule r, BigDecimal workload,
                                       Date start, Date end, ScheduleConfigDTO config) {
        if (r.getDevStartDate() == null || r.getDevEndDate() == null || start == null || end == null) {
            return workload;
        }
        LocalDate from = toLocalDate(r.getDevStartDate());
        LocalDate to = toLocalDate(r.getDevEndDate());
        LocalDate rangeFrom = toLocalDate(start);
        // end 是 parseDateEnd(月末+1天)，这里按"<= 月末"处理，即 rangeTo = end - 1 天
        LocalDate rangeTo = toLocalDate(end).minusDays(1);
        int totalWorkdays = 0;
        int inRangeWorkdays = 0;
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            if (ScheduleDateUtils.isDateSkipped(d, config)) continue;
            totalWorkdays++;
            if (!d.isBefore(rangeFrom) && !d.isAfter(rangeTo)) inRangeWorkdays++;
        }
        if (totalWorkdays == 0 || inRangeWorkdays == 0) {
            // 区间内无工作日(极端：整段都是节假日)，不摊给本月；但若完全没工作日可取原值兜底
            return totalWorkdays == 0 ? workload : BigDecimal.ZERO;
        }
        if (inRangeWorkdays == totalWorkdays) return workload; // 整段都在本月，全额
        return workload.multiply(BigDecimal.valueOf(inRangeWorkdays))
                .divide(BigDecimal.valueOf(totalWorkdays), 4, java.math.RoundingMode.HALF_UP);
    }

    /** 延期原因文案常量（与 AI skill 文档口径一致） */
    private static final String CAUSE_LATE_REQUEST = "录入过晚";
    private static final String CAUSE_STRETCHED = "周期被挤占拉长";
    private static final String CAUSE_SLOW_REVIEW = "评审延迟";
    private static final String CAUSE_CHANGED = "需求变更";
    private static final String CAUSE_PLAN_OVERFLOW = "计划溢出版本周期";
    private static final String CAUSE_SLOW_EXEC = "执行偏慢";

    /**
     * 延期原因分析：对逾期需求(与界面超时卡片同口径)按可归因因素分类。
     * 原因来自真实时间字段，不臆测：录入过晚(录入距结束<=3天)/周期被挤占拉长(跨度>工时或remark标记)/
     * 评审延迟(评审-录入>=3天)/需求变更(changeDate或changeContent)/计划溢出(结束日>版本截止日)/执行偏慢(兜底)。
     */
    public DelayCauseAnalysisVO delayCauseAnalysis() {
        Set<String> archivedIds = archivedIterationIds();
        List<PmRequirement> reqs = loadActiveRequirements(archivedIds);
        fillScheduleEndDate(reqs);
        Map<String, PmIteration> iterById = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .select(PmIteration::getId, PmIteration::getCode, PmIteration::getEndDate))
                .stream().collect(Collectors.toMap(PmIteration::getId, i -> i, (a, b) -> a));
        // 一次查排期起止日+remark，按 reqId 聚合(取最早开始/最晚结束，remark 拼接是否含"周期拉长")
        Map<String, Date> startByReq = new HashMap<>();
        Map<String, Boolean> stretchedByReq = new HashMap<>();
        for (PmDevSchedule s : devScheduleMapper.selectList(
                new LambdaQueryWrapper<PmDevSchedule>()
                        .select(PmDevSchedule::getReqId, PmDevSchedule::getDevStartDate,
                                PmDevSchedule::getDevEndDate, PmDevSchedule::getRemark))) {
            if (s.getReqId() == null) continue;
            if (s.getDevStartDate() != null) {
                startByReq.merge(s.getReqId(), s.getDevStartDate(), (a, b) -> a.before(b) ? a : b);
            }
            if (s.getRemark() != null && s.getRemark().contains("周期拉长")) {
                stretchedByReq.put(s.getReqId(), true);
            }
        }
        Date now = new Date();
        LocalDate today = toLocalDate(now);
        Map<String, Integer> causeCounts = new LinkedHashMap<>();
        Map<String, Integer> primaryDist = new LinkedHashMap<>();
        List<DelayCauseAnalysisVO.DelayItem> items = new ArrayList<>();
        int overdueTotal = 0;
        long requestWindowSum = 0;
        int requestWindowCnt = 0;
        int lateRequestCnt = 0;
        for (PmRequirement r : reqs) {
            if (!isScheduleOverdueLikeUi(r, now)) continue;
            overdueTotal++;
            LocalDate end = r.getDevEndDate() != null ? toLocalDate(r.getDevEndDate()) : null;
            LocalDate request = r.getRequestDate() != null ? toLocalDate(r.getRequestDate()) : null;
            LocalDate review = r.getReviewDate() != null ? toLocalDate(r.getReviewDate()) : null;
            LocalDate devStart = startByReq.get(r.getId()) != null ? toLocalDate(startByReq.get(r.getId())) : null;

            List<String> causes = new ArrayList<>();
            // 1) 录入过晚：无录入日期，或录入到研发结束 <=3 天
            int requestWindow = -1;
            if (end != null && request != null) {
                requestWindow = (int) java.time.temporal.ChronoUnit.DAYS.between(request, end);
                requestWindowSum += requestWindow;
                requestWindowCnt++;
            }
            boolean lateRequest = request == null || requestWindow <= 3;
            if (lateRequest) { causes.add(CAUSE_LATE_REQUEST); lateRequestCnt++; }
            // 2) 周期被挤占拉长：remark 标记，或跨度天数 > 工时
            int spanDays = (devStart != null && end != null)
                    ? (int) java.time.temporal.ChronoUnit.DAYS.between(devStart, end) + 1 : 0;
            BigDecimal wl = r.getWorkload();
            boolean stretched = Boolean.TRUE.equals(stretchedByReq.get(r.getId()))
                    || (wl != null && spanDays > wl.intValue());
            if (stretched) causes.add(CAUSE_STRETCHED);
            // 3) 评审延迟：评审日 - 录入日 >= 3 天
            if (review != null && request != null
                    && java.time.temporal.ChronoUnit.DAYS.between(request, review) >= 3) {
                causes.add(CAUSE_SLOW_REVIEW);
            }
            // 4) 需求变更：changeDate 非空 或 changeContent 有实质内容(排除"暂无变更")
            String cc = r.getChangeContent();
            boolean changed = r.getChangeDate() != null
                    || (cc != null && !cc.isBlank() && !cc.contains("暂无变更"));
            if (changed) causes.add(CAUSE_CHANGED);
            // 5) 计划溢出：结束日 > 版本截止日
            PmIteration it = r.getIterationId() != null ? iterById.get(r.getIterationId()) : null;
            boolean planOverflow = end != null && it != null && it.getEndDate() != null
                    && end.isAfter(toLocalDate(it.getEndDate()));
            if (planOverflow) causes.add(CAUSE_PLAN_OVERFLOW);
            // 6) 兜底：执行偏慢
            if (causes.isEmpty()) causes.add(CAUSE_SLOW_EXEC);

            // 主因优先级：录入过晚 > 周期挤占 > 计划溢出 > 评审延迟 > 需求变更 > 执行偏慢
            String primary = pickPrimary(causes);
            causes.forEach(c -> causeCounts.merge(c, 1, Integer::sum));
            primaryDist.merge(primary, 1, Integer::sum);
            int overdueDays = end != null ? (int) java.time.temporal.ChronoUnit.DAYS.between(end, today) : 0;
            String ver = it != null ? it.getCode() : "未纳入版本";
            String verFinal = ver;
            items.add(new DelayCauseAnalysisVO.DelayItem()
                    .setReqNo(r.getReqNo()).setFeaturePath(featurePath(r)).setVersionCode(verFinal)
                    .setStatus(r.getStatus()).setRequestDate(fmtDate(r.getRequestDate()))
                    .setReviewDate(fmtDate(r.getReviewDate()))
                    .setDevStartDate(fmtDate(startByReq.get(r.getId()))).setDevEndDate(fmtDate(r.getDevEndDate()))
                    .setWorkload(wl).setRequestToEndDays(Math.max(0, requestWindow)).setSpanDays(spanDays)
                    .setCauses(String.join(",", causes)).setPrimaryCause(primary)
                    .setOverdueDays(Math.max(0, overdueDays)));
        }
        // 按录入窗口从短到长(录入越晚越靠前)排序，便于 AI 先讲主因
        List<DelayCauseAnalysisVO.DelayItem> top = items.stream()
                .sorted((a, b) -> Integer.compare(a.getRequestToEndDays(), b.getRequestToEndDays()))
                .limit(40).collect(Collectors.toList());
        return new DelayCauseAnalysisVO()
                .setGeneratedAt(nowText()).setOverdueTotal(overdueTotal)
                .setCauseCounts(causeCounts).setPrimaryCauseDistribution(primaryDist)
                .setAvgRequestToEndDays(requestWindowCnt == 0 ? 0
                        : Math.round(requestWindowSum * 100.0 / requestWindowCnt) / 100.0)
                .setLateRequestRate(overdueTotal == 0 ? 0
                        : Math.round(lateRequestCnt * 10000.0 / overdueTotal) / 100.0)
                .setItems(top);
    }

    /** 按优先级从命中原因中选主因 */
    private String pickPrimary(List<String> causes) {
        for (String c : new String[]{CAUSE_LATE_REQUEST, CAUSE_STRETCHED, CAUSE_PLAN_OVERFLOW,
                CAUSE_SLOW_REVIEW, CAUSE_CHANGED, CAUSE_SLOW_EXEC}) {
            if (causes.contains(c)) return c;
        }
        return causes.isEmpty() ? CAUSE_SLOW_EXEC : causes.get(0);
    }

    /** 2. 版本健康度看板 */
    public IterationHealthVO iterationHealth() {
        Set<String> archivedIds = archivedIterationIds();
        List<PmIteration> iterations = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .eq(PmIteration::getDelFlag, 0)
                        .orderByAsc(PmIteration::getStartDate));
        List<PmRequirement> reqs = loadActiveRequirements(archivedIds);
        fillScheduleEndDate(reqs);
        Map<String, List<PmRequirement>> byIter = reqs.stream()
                .filter(r -> r.getIterationId() != null)
                .collect(Collectors.groupingBy(PmRequirement::getIterationId));
        // 版本ID -> 转测节点数（一次查询）
        List<cn.com.mfish.project.entity.PmIterationTestNode> nodes =
                iterationTestNodeMapper.selectList(new LambdaQueryWrapper<cn.com.mfish.project.entity.PmIterationTestNode>());
        Map<String, Integer> nodeCountByIter = nodes.stream()
                .filter(n -> n.getIterationId() != null)
                .collect(Collectors.groupingBy(cn.com.mfish.project.entity.PmIterationTestNode::getIterationId,
                        Collectors.summingInt(n -> 1)));
        Date now = new Date();
        List<IterationHealthVO.IterationHealth> list = new ArrayList<>();
        for (PmIteration it : iterations) {
            if (ARCHIVED_STATUS.equals(it.getStatus())) continue;
            List<PmRequirement> ir = byIter.getOrDefault(it.getId(), List.of());
            int total = ir.size();
            int done = (int) ir.stream().filter(r -> progressOf(r) >= 100).count();
            int overdue = (int) ir.stream().filter(r -> isScheduleOverdueLikeUi(r, now)).count();
            double rate = total == 0 ? 0 : Math.round(done * 10000.0 / total) / 100.0;
            Integer daysMilestone = daysToNearestMilestone(it, now);
            String level;
            if (total > 0 && done == total) level = "done";
            else if (overdue > 0 || (daysMilestone != null && daysMilestone < 0)) level = "risk";
            else if (daysMilestone != null && daysMilestone <= 7) level = "warning";
            else level = "healthy";
            list.add(new IterationHealthVO.IterationHealth()
                    .setId(it.getId()).setCode(it.getCode()).setName(it.getName()).setStatus(it.getStatus())
                    .setStartDate(fmtDate(it.getStartDate())).setEndDate(fmtDate(it.getEndDate()))
                    .setReleaseDate(fmtDate(it.getReleaseDate()))
                    .setRequirementTotal(total).setRequirementDone(done).setCompletionRate(rate)
                    .setOverdueCount(overdue)
                    .setTestNodeCount(nodeCountByIter.getOrDefault(it.getId(), 0))
                    .setDaysToNearestMilestone(daysMilestone).setHealthLevel(level));
        }
        return new IterationHealthVO().setGeneratedAt(nowText()).setIterationCount(list.size())
                .setIterations(list);
    }

    /** 3. 逾期与风险明细：三类超时口径与前端统一，按版本/状态分组 */
    public OverdueBreakdownVO overdueBreakdown() {
        Set<String> archivedIds = archivedIterationIds();
        List<PmRequirement> reqs = loadActiveRequirements(archivedIds);
        fillScheduleEndDate(reqs);
        // 版本ID -> code / 截止日
        Map<String, PmIteration> iterById = iterationMapper.selectList(
                new LambdaQueryWrapper<PmIteration>()
                        .select(PmIteration::getId, PmIteration::getCode, PmIteration::getEndDate,
                                PmIteration::getDelFlag))
                .stream().collect(Collectors.toMap(PmIteration::getId, i -> i, (a, b) -> a));
        Date now = new Date();
        Map<String, Integer> byIter = new LinkedHashMap<>();
        Map<String, Integer> byStatus = new LinkedHashMap<>();
        List<OverdueBreakdownVO.OverdueItem> items = new ArrayList<>();
        int scheduleCnt = 0, planCnt = 0, testNodeCnt = 0, anyCnt = 0;
        for (PmRequirement r : reqs) {
            boolean sOver = isScheduleOverdueLikeUi(r, now);
            boolean pOver = isPlanOverdueLikeUi(r, iterById);
            boolean tOver = isTestNodeOverdueLikeUi(r, now);
            if (!sOver && !pOver && !tOver) continue;
            anyCnt++;
            if (sOver) scheduleCnt++;
            if (pOver) planCnt++;
            if (tOver) testNodeCnt++;
            String status = r.getStatus() == null ? "未知" : r.getStatus();
            String ver = r.getIterationId() != null && iterById.containsKey(r.getIterationId())
                    ? iterById.get(r.getIterationId()).getCode() : "未纳入版本";
            byStatus.merge(status, 1, Integer::sum);
            byIter.merge(ver, 1, Integer::sum);
            StringBuilder types = new StringBuilder();
            if (sOver) types.append("研发结束日超期,");
            if (pOver) types.append("排计划超期,");
            if (tOver) types.append("转测超期,");
            int days = 0;
            if (r.getDevEndDate() != null) {
                days = (int) java.time.temporal.ChronoUnit.DAYS.between(
                        toLocalDate(r.getDevEndDate()), toLocalDate(now));
            }
            items.add(new OverdueBreakdownVO.OverdueItem()
                    .setReqNo(r.getReqNo()).setFeaturePath(featurePath(r)).setVersionCode(ver)
                    .setStatus(status).setDevEndDate(fmtDate(r.getDevEndDate()))
                    .setOverdueTypes(types.toString().replaceAll(",$", ""))
                    .setOverdueDays(Math.max(0, days)));
        }
        List<OverdueBreakdownVO.OverdueItem> top = items.stream()
                .sorted((a, b) -> Integer.compare(b.getOverdueDays(), a.getOverdueDays()))
                .limit(30).collect(Collectors.toList());
        return new OverdueBreakdownVO()
                .setGeneratedAt(nowText()).setTotalRequirements(reqs.size())
                .setScheduleOverdueCount(scheduleCnt).setPlanOverdueCount(planCnt)
                .setTestNodeOverdueCount(testNodeCnt).setAnyOverdueCount(anyCnt)
                .setOverdueByIteration(byIter).setOverdueByStatus(byStatus).setTopOverdue(top);
    }

    /** 排计划超期：研发结束日 > 归属版本管理周期截止日 */
    private boolean isPlanOverdueLikeUi(PmRequirement r, Map<String, PmIteration> iterById) {
        if (r.getDevEndDate() == null || r.getIterationId() == null) return false;
        PmIteration it = iterById.get(r.getIterationId());
        if (it == null || it.getEndDate() == null) return false;
        return r.getDevEndDate().after(it.getEndDate());
    }

    /**
     * 转测超期——与前端 isTestNodeOverdue 同口径：仅"开发中"命中，且需求【自己绑定的转测节点日】
     * (pm_requirement.test_node_date，来自 testNodeId) <= 今天。禁止用"版本最早转测节点"代替——
     * 那会把所有开发中需求都误判为转测超期（如 v1.3.9 误报 20 个，实际 17 个）。
     */
    private boolean isTestNodeOverdueLikeUi(PmRequirement r, Date now) {
        if (!"开发中".equals(r.getStatus())) return false;
        Date node = r.getTestNodeDate();
        if (node == null) return false;
        LocalDate nodeDate = toLocalDate(node);
        LocalDate today = toLocalDate(now);
        return !nodeDate.isAfter(today);
    }

    /** 4. 交付趋势与吞吐：按周分桶交付/开工/工时，计算 WIP 与平均周期 */
    public DeliveryTrendVO deliveryTrend(int weeks) {
        if (weeks <= 0) weeks = 8;
        Set<String> archivedIds = archivedIterationIds();
        List<PmRequirement> reqs = loadActiveRequirements(archivedIds);
        fillScheduleEndDate(reqs);
        List<PmDevSchedule> schedules = devScheduleMapper.selectList(
                new LambdaQueryWrapper<PmDevSchedule>()
                        .select(PmDevSchedule::getReqId, PmDevSchedule::getWorkload,
                                PmDevSchedule::getDevStartDate, PmDevSchedule::getDevEndDate));
        LocalDate today = LocalDate.now();
        LocalDate thisMonday = today.with(java.time.DayOfWeek.MONDAY);
        LocalDate start = thisMonday.minusWeeks(weeks - 1);
        List<DeliveryTrendVO.WeekTrend> trend = new ArrayList<>();
        int delivered = 0;
        double cycleSum = 0;
        int cycleCnt = 0;
        for (int i = 0; i < weeks; i++) {
            LocalDate ws = start.plusWeeks(i);
            LocalDate we = ws.plusDays(6);
            final LocalDate fws = ws, fwe = we;
            int weekDelivered = (int) reqs.stream()
                    .filter(r -> r.getDevEndDate() != null)
                    .filter(r -> {
                        LocalDate e = toLocalDate(r.getDevEndDate());
                        return !e.isBefore(fws) && !e.isAfter(fwe) && progressOf(r) >= 100;
                    }).count();
            int weekStarted = (int) schedules.stream()
                    .filter(s -> s.getDevStartDate() != null)
                    .filter(s -> {
                        LocalDate d = toLocalDate(s.getDevStartDate());
                        return !d.isBefore(fws) && !d.isAfter(fwe);
                    }).count();
            double weekWorkload = schedules.stream()
                    .filter(s -> s.getDevStartDate() != null)
                    .filter(s -> {
                        LocalDate d = toLocalDate(s.getDevStartDate());
                        return !d.isBefore(fws) && !d.isAfter(fwe);
                    })
                    .mapToDouble(s -> s.getWorkload() == null ? 0 : s.getWorkload().doubleValue()).sum();
            delivered += weekDelivered;
            trend.add(new DeliveryTrendVO.WeekTrend()
                    .setWeekStart(ws.toString()).setWeekEnd(we.toString())
                    .setDelivered(weekDelivered).setStarted(weekStarted)
                    .setWorkload(Math.round(weekWorkload * 100) / 100.0));
        }
        // 平均周期：按需求聚合排期跨度（最早开始~最晚结束）
        Map<String, List<PmDevSchedule>> byReq = schedules.stream()
                .filter(s -> s.getReqId() != null).collect(Collectors.groupingBy(PmDevSchedule::getReqId));
        for (List<PmDevSchedule> ss : byReq.values()) {
            java.util.Optional<Date> min = ss.stream().map(PmDevSchedule::getDevStartDate)
                    .filter(Objects::nonNull).min(Date::compareTo);
            java.util.Optional<Date> max = ss.stream().map(PmDevSchedule::getDevEndDate)
                    .filter(Objects::nonNull).max(Date::compareTo);
            if (min.isPresent() && max.isPresent()) {
                cycleSum += java.time.temporal.ChronoUnit.DAYS.between(
                        toLocalDate(min.get()), toLocalDate(max.get())) + 1;
                cycleCnt++;
            }
        }
        int wip = (int) reqs.stream().filter(r -> {
            String phase = pmDictService.statusPhase(r.getStatus());
            return PmDictCodes.PHASE_PRE.equals(phase) || PmDictCodes.PHASE_DEV.equals(phase)
                    || "待转测".equals(r.getStatus());
        }).count();
        return new DeliveryTrendVO()
                .setStartDate(start.toString()).setEndDate(thisMonday.plusDays(6).toString())
                .setGeneratedAt(nowText()).setWeekCount(weeks).setTotalDelivered(delivered)
                .setCurrentWip(wip)
                .setAvgCycleDays(cycleCnt == 0 ? 0 : Math.round(cycleSum / cycleCnt * 100) / 100.0)
                .setWeeklyTrend(trend);
    }

    /** 5. 排期质量诊断：周期拉长率 / 钉住率 / 并行度 */
    public ScheduleQualityVO scheduleQuality() {
        Set<String> archivedIds = archivedIterationIds();
        Set<String> archivedReqIds = archivedIds.isEmpty() ? Set.of()
                : requirementMapper.selectList(new LambdaQueryWrapper<PmRequirement>()
                        .select(PmRequirement::getId).in(PmRequirement::getIterationId, archivedIds))
                        .stream().map(PmRequirement::getId).collect(Collectors.toSet());
        List<PmDevSchedule> rows = devScheduleMapper.selectList(
                new LambdaQueryWrapper<PmDevSchedule>()
                        .select(PmDevSchedule::getReqId, PmDevSchedule::getPersonName,
                                PmDevSchedule::getDevRole, PmDevSchedule::getWorkload,
                                PmDevSchedule::getIsPinned, PmDevSchedule::getRemark,
                                PmDevSchedule::getDevStartDate, PmDevSchedule::getDevEndDate))
                .stream().filter(r -> r.getReqId() == null || !archivedReqIds.contains(r.getReqId()))
                .collect(Collectors.toList());
        Map<String, ScheduleQualityVO.PersonQuality> byPerson = new LinkedHashMap<>();
        int stretched = 0, pinned = 0;
        BigDecimal total = BigDecimal.ZERO;
        Set<String> personDays = new HashSet<>();
        for (PmDevSchedule r : rows) {
            String name = r.getPersonName() == null || r.getPersonName().isBlank() ? "未分配" : r.getPersonName().trim();
            BigDecimal w = r.getWorkload() == null ? BigDecimal.ZERO : r.getWorkload();
            boolean isStretched = r.getRemark() != null && r.getRemark().contains("周期拉长");
            boolean isPinned = Boolean.TRUE.equals(r.getIsPinned());
            if (isStretched) stretched++;
            if (isPinned) pinned++;
            total = total.add(w);
            ScheduleQualityVO.PersonQuality pq = byPerson.computeIfAbsent(name, k ->
                    new ScheduleQualityVO.PersonQuality().setName(k).setWorkload(BigDecimal.ZERO));
            pq.setTaskCount(pq.getTaskCount() + 1);
            pq.setWorkload(pq.getWorkload().add(w));
            if (isStretched) pq.setStretchedCount(pq.getStretchedCount() + 1);
            if (isPinned) pq.setPinnedCount(pq.getPinnedCount() + 1);
            if (r.getDevStartDate() != null) {
                personDays.add(name + "|" + fmtDate(r.getDevStartDate()));
            }
        }
        int totalRows = rows.size();
        List<ScheduleQualityVO.PersonQuality> persons = byPerson.values().stream()
                .sorted((a, b) -> Integer.compare(b.getStretchedCount(), a.getStretchedCount()))
                .collect(Collectors.toList());
        double dailyConcurrency = personDays.isEmpty() ? 0
                : Math.round((double) totalRows / personDays.size() * 100) / 100.0;
        return new ScheduleQualityVO()
                .setGeneratedAt(nowText()).setTotalSchedules(totalRows)
                .setStretchedCount(stretched)
                .setStretchedRate(totalRows == 0 ? 0 : Math.round(stretched * 10000.0 / totalRows) / 100.0)
                .setPinnedCount(pinned)
                .setPinnedRate(totalRows == 0 ? 0 : Math.round(pinned * 10000.0 / totalRows) / 100.0)
                .setTotalWorkload(total).setAvgDailyConcurrency(dailyConcurrency)
                .setPersons(persons);
    }

    /** 6. 需求结构与范围：模块/功能层级/优先级分布 + 工时集中度 */
    public RequirementStructureVO requirementStructure() {
        Set<String> archivedIds = archivedIterationIds();
        List<PmRequirement> reqs = loadActiveRequirements(archivedIds);
        Map<String, Integer> moduleDist = new LinkedHashMap<>();
        Map<String, Integer> level1Dist = new LinkedHashMap<>();
        Map<String, Integer> priorityDist = new LinkedHashMap<>();
        Map<String, BigDecimal> workloadByModule = new LinkedHashMap<>();
        BigDecimal total = BigDecimal.ZERO;
        List<RequirementStructureVO.TopRequirement> tops = new ArrayList<>();
        for (PmRequirement r : reqs) {
            String module = cleanFeatureSegment(r.getModule());
            String l1 = cleanFeatureSegment(r.getLevel1Feature());
            String priority = r.getPriority() == null || r.getPriority().isBlank() ? "未设" : r.getPriority();
            moduleDist.merge(module == null ? "未分类" : module, 1, Integer::sum);
            level1Dist.merge(l1 == null ? "未分类" : l1, 1, Integer::sum);
            priorityDist.merge(priority, 1, Integer::sum);
            BigDecimal w = r.getWorkload() == null ? BigDecimal.ZERO : r.getWorkload();
            total = total.add(w);
            workloadByModule.merge(module == null ? "未分类" : module, w, BigDecimal::add);
            tops.add(new RequirementStructureVO.TopRequirement()
                    .setReqNo(r.getReqNo()).setFeaturePath(featurePath(r))
                    .setModule(module).setWorkload(w).setStatus(r.getStatus()));
        }
        List<RequirementStructureVO.TopRequirement> top10 = tops.stream()
                .sorted((a, b) -> b.getWorkload().compareTo(a.getWorkload()))
                .limit(10).collect(Collectors.toList());
        return new RequirementStructureVO()
                .setGeneratedAt(nowText()).setTotalRequirements(reqs.size()).setTotalWorkload(total)
                .setModuleDistribution(moduleDist).setLevel1Distribution(level1Dist)
                .setPriorityDistribution(priorityDist).setWorkloadByModule(workloadByModule)
                .setTopWorkload(top10);
    }

    private Date parseDateStart(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return java.sql.Date.valueOf(LocalDate.parse(s.trim(), DATE_FMT));
        } catch (Exception e) {
            return null;
        }
    }

    private Date parseDateEnd(String s) {
        if (s == null || s.isBlank()) return null;
        try {
            return java.sql.Date.valueOf(LocalDate.parse(s.trim(), DATE_FMT).plusDays(1));
        } catch (Exception e) {
            return null;
        }
    }

    private String nowText() {
        return java.time.LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /** 距离最近里程碑（转测节点/发版日）的天数；已过为负数，无里程碑返回 null */
    private Integer daysToNearestMilestone(PmIteration it, Date now) {
        LocalDate today = toLocalDate(now);
        List<LocalDate> candidates = new ArrayList<>();
        List<cn.com.mfish.project.entity.PmIterationTestNode> nodes =
                iterationTestNodeMapper.selectList(new LambdaQueryWrapper<cn.com.mfish.project.entity.PmIterationTestNode>()
                        .select(cn.com.mfish.project.entity.PmIterationTestNode::getNodeDate)
                        .eq(cn.com.mfish.project.entity.PmIterationTestNode::getIterationId, it.getId())
                        .eq(cn.com.mfish.project.entity.PmIterationTestNode::getDelFlag, 0));
        for (cn.com.mfish.project.entity.PmIterationTestNode n : nodes) {
            if (n.getNodeDate() != null) {
                candidates.add(toLocalDate(n.getNodeDate()));
            }
        }
        if (it.getReleaseDate() != null) {
            candidates.add(toLocalDate(it.getReleaseDate()));
        }
        return candidates.stream().min(java.util.Comparator.comparingInt(d -> (int) Math.abs(java.time.temporal.ChronoUnit.DAYS.between(today, d))))
                .map(d -> (int) java.time.temporal.ChronoUnit.DAYS.between(today, d)).orElse(null);
    }

    private YearMonth parseMonth(String month) {
        if (month == null || month.isBlank()) {
            return YearMonth.now();
        }
        try {
            return YearMonth.parse(month.trim(), DateTimeFormatter.ofPattern("yyyy-MM"));
        } catch (Exception e) {
            return YearMonth.now();
        }
    }
}
