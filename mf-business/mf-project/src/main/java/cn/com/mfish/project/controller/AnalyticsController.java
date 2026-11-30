package cn.com.mfish.project.controller;

import cn.com.mfish.common.core.web.Result;
import cn.com.mfish.common.log.annotation.Log;
import cn.com.mfish.common.oauth.annotation.DataScope;
import cn.com.mfish.common.oauth.annotation.DataScopes;
import cn.com.mfish.common.oauth.annotation.RequiresPermissions;
import cn.com.mfish.common.oauth.common.DataScopeType;
import cn.com.mfish.project.dto.ProjectProgressVO;
import cn.com.mfish.project.dto.WeeklyReportVO;
import cn.com.mfish.project.dto.WorkloadByPersonVO;
import cn.com.mfish.project.dto.IterationHealthVO;
import cn.com.mfish.project.dto.OverdueBreakdownVO;
import cn.com.mfish.project.dto.DeliveryTrendVO;
import cn.com.mfish.project.dto.ScheduleQualityVO;
import cn.com.mfish.project.dto.RequirementStructureVO;
import cn.com.mfish.project.dto.DelayCauseAnalysisVO;
import cn.com.mfish.project.service.ProjectAnalyticsService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * @description: 项目数据汇总分析(供 AI 分析与看板概览)
 * 与 /requirement/all 拉全量明细相反，本控制器只返回聚合后的紧凑指标，
 * 显著减少 AI 分析时的 token 消耗，避免触发模型 TPM 限流。
 * @author: mfish
 * @date: 2026-11-03
 * @version: V2.4.1
 */
@Slf4j
@Tag(name = "项目汇总分析")
@RestController
@RequestMapping("/analytics")
public class AnalyticsController {

    @Resource
    private ProjectAnalyticsService analyticsService;

    /**
     * 项目进度汇总(按月份聚焦)
     * 口径：仅统计"管理周期[startDate,endDate]与本月有交集"的版本(迭代)下的需求，
     * 不会把全量历史需求混入。返回这些本月项目的状态分布/完成率/工时/交付/逾期等紧凑指标。
     */
    @Operation(summary = "项目进度汇总-按月(版本周期落到本月)", description = "仅统计管理周期[startDate,endDate]与本月有交集、或已开始且未设结束日期(进行中/规划中)的版本下的需求, 返回状态分布/迭代完成率/总工时/本月交付/逾期等紧凑指标, 供AI分析, 不含明细")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_iteration", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/project-progress")
    @RequiresPermissions("project:requirement:query")
    public Result<ProjectProgressVO> projectProgress(
            @Parameter(name = "month", description = "统计月份 yyyy-MM, 为空取当前月")
            @RequestParam(required = false) String month) {
        return Result.ok(analyticsService.getMonthlyProgress(month), "项目进度汇总-查询成功!");
    }

    /**
     * 项目周报数据汇总(本周)
     * 返回本周(周一至周日)各迭代版本进度 / 进行中需求明细 / 下周计划等紧凑数据，
     * 供 AI 按"本周工作 / 下周工作"格式生成周报，不含全量明细。
     */
    @Operation(summary = "项目周报数据汇总-本周", description = "返回本周(周一至周日)各迭代版本进度/进行中需求明细/下周计划等紧凑数据, 供AI生成周报, 不含全量明细")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_iteration", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/weekly-report")
    @RequiresPermissions("project:requirement:query")
    public Result<WeeklyReportVO> weeklyReport() {
        return Result.ok(analyticsService.weeklyReport(), "项目周报数据汇总-查询成功!");
    }

    // ===================== 扩展汇总工具（供 AI 出六类分析报告） =====================

    @Operation(summary = "人员工时与负载汇总", description = "按人员聚合排期工时(前/后端/测试)并标记过载/正常/空闲, 供AI分析人效与转派建议, 不含明细")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/workload-by-person")
    @RequiresPermissions("project:requirement:query")
    public Result<WorkloadByPersonVO> workloadByPerson(
            @Parameter(name = "month", description = "统计月份 yyyy-MM(如本月/上月), 按月统计会纳入该月所有排期(含已归档版本); 与startDate/endDate二选一, month优先")
            @RequestParam(required = false) String month,
            @Parameter(name = "startDate", description = "统计起始日 yyyy-MM-dd, 为空不限")
            @RequestParam(required = false) String startDate,
            @Parameter(name = "endDate", description = "统计截止日 yyyy-MM-dd, 为空不限")
            @RequestParam(required = false) String endDate) {
        return Result.ok(analyticsService.workloadByPerson(month, startDate, endDate), "人员负载汇总-查询成功!");
    }

    @Operation(summary = "版本健康度看板", description = "各版本需求完成率/逾期数/转测节点数/最近里程碑/健康度分级, 供AI出版本风险报告")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_iteration", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/iteration-health")
    @RequiresPermissions("project:requirement:query")
    public Result<IterationHealthVO> iterationHealth() {
        return Result.ok(analyticsService.iterationHealth(), "版本健康度汇总-查询成功!");
    }

    @Operation(summary = "逾期与风险明细汇总", description = "三类超时(研发结束日超期/排计划超期/转测超期)分别统计, 按版本与状态分组并给TOP卡点, 口径与界面一致")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_iteration", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/overdue-breakdown")
    @RequiresPermissions("project:requirement:query")
    public Result<OverdueBreakdownVO> overdueBreakdown() {
        return Result.ok(analyticsService.overdueBreakdown(), "逾期明细汇总-查询成功!");
    }

    @Operation(summary = "交付趋势与吞吐汇总", description = "按周分桶交付数/开工数/排期工时, 累计交付/在制WIP/平均周期, 供AI分析交付节奏")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/delivery-trend")
    @RequiresPermissions("project:requirement:query")
    public Result<DeliveryTrendVO> deliveryTrend(
            @Parameter(name = "weeks", description = "统计周数, 默认8")
            @RequestParam(required = false, defaultValue = "8") int weeks) {
        return Result.ok(analyticsService.deliveryTrend(weeks), "交付趋势汇总-查询成功!");
    }

    @Operation(summary = "排期质量诊断汇总", description = "周期拉长率/钉住率/人均每日并行度, 按人员诊断排期质量, 供AI分析并行挤占与排期健康度")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/schedule-quality")
    @RequiresPermissions("project:requirement:query")
    public Result<ScheduleQualityVO> scheduleQuality() {
        return Result.ok(analyticsService.scheduleQuality(), "排期质量汇总-查询成功!");
    }

    @Operation(summary = "需求结构与范围汇总", description = "模块/一级功能/优先级分布 + 模块工时分布 + 工时TOP10需求, 供AI分析需求范围与集中度")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant)
    })
    @GetMapping("/requirement-structure")
    @RequiresPermissions("project:requirement:query")
    public Result<RequirementStructureVO> requirementStructure() {
        return Result.ok(analyticsService.requirementStructure(), "需求结构汇总-查询成功!");
    }

    @Operation(summary = "延期原因分析", description = "对逾期需求按录入过晚/周期挤占拉长/评审延迟/需求变更/计划溢出/执行偏慢分类统计, 含录入窗口/主因分布, 供AI分析延期根因")
    @DataScopes({
            @DataScope(table = "pm_requirement", type = DataScopeType.Tenant),
            @DataScope(table = "pm_iteration", type = DataScopeType.Tenant),
            @DataScope(table = "pm_dev_schedule", type = DataScopeType.Tenant)
    })
    @GetMapping("/delay-cause-analysis")
    @RequiresPermissions("project:requirement:query")
    public Result<DelayCauseAnalysisVO> delayCauseAnalysis() {
        return Result.ok(analyticsService.delayCauseAnalysis(), "延期原因分析-查询成功!");
    }
}
