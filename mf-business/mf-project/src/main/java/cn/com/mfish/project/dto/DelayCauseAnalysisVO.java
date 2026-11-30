package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;
import java.util.Map;

/**
 * @description: 延期原因分析汇总视图对象（供 AI 分析"为什么延期"）
 * 对已逾期需求按可归因因素分类：录入过晚/周期被挤占拉长/评审延迟/需求变更/计划溢出/执行偏慢。
 * 因素口径全部来自需求表与排期表的真实时间字段，不含主观臆测。
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "延期原因分析汇总(供AI分析, 紧凑无明细)")
public class DelayCauseAnalysisVO {

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "纳入分析的逾期需求总数(与界面超时需求同口径)")
    private int overdueTotal;

    @Schema(description = "各原因命中数(同一需求可命中多个原因, 故各项之和可能大于总数)")
    private Map<String, Integer> causeCounts;

    @Schema(description = "主因分布(每条逾期需求归入一个主因, 之和=overdueTotal)")
    private Map<String, Integer> primaryCauseDistribution;

    @Schema(description = "从录入到研发结束的平均天数(反映需求留给研发的窗口)")
    private double avgRequestToEndDays;

    @Schema(description = "录入过晚的需求占比(0-1)")
    private double lateRequestRate;

    @Schema(description = "逾期需求原因分析明细(按录入窗口从短到长排序, 上限40条)")
    private List<DelayItem> items;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单条逾期需求的归因")
    public static class DelayItem {
        @Schema(description = "需求编号")
        private Integer reqNo;
        @Schema(description = "功能路径(一级>二级>三级)")
        private String featurePath;
        @Schema(description = "版本号")
        private String versionCode;
        @Schema(description = "状态")
        private String status;
        @Schema(description = "录入日期(yyyy-MM-dd)")
        private String requestDate;
        @Schema(description = "评审日期(yyyy-MM-dd)")
        private String reviewDate;
        @Schema(description = "排期开始(yyyy-MM-dd)")
        private String devStartDate;
        @Schema(description = "排期结束(yyyy-MM-dd)")
        private String devEndDate;
        @Schema(description = "预估工时(人天)")
        private java.math.BigDecimal workload;
        @Schema(description = "录入到结束的天数(研发窗口)")
        private int requestToEndDays;
        @Schema(description = "排期跨度天数")
        private int spanDays;
        @Schema(description = "命中的原因(逗号分隔)")
        private String causes;
        @Schema(description = "主因")
        private String primaryCause;
        @Schema(description = "逾期天数")
        private int overdueDays;
    }
}
