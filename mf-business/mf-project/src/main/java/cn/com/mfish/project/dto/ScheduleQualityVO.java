package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.math.BigDecimal;
import java.util.List;

/**
 * @description: 排期质量诊断汇总视图对象（供 AI 分析排期健康度 / 并行挤占 / 钉住情况）
 * 数据来源 pm_dev_schedule 的 remark(周期拉长标记) / isPinned / 起止日与工时。
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "排期质量诊断汇总(供AI分析, 紧凑无明细)")
public class ScheduleQualityVO {

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "排期明细总行数")
    private int totalSchedules;

    @Schema(description = "被并行挤占拉长的任务数(remark含'周期拉长')")
    private int stretchedCount;

    @Schema(description = "周期拉长占比(0-1, 两位小数)")
    private double stretchedRate;

    @Schema(description = "钉住任务数(isPinned=1)")
    private int pinnedCount;

    @Schema(description = "钉住占比(0-1, 两位小数)")
    private double pinnedRate;

    @Schema(description = "总排期工时(人天)")
    private BigDecimal totalWorkload;

    @Schema(description = "人均每日并行任务数(总明细行/去重人天)")
    private double avgDailyConcurrency;

    @Schema(description = "按人员的质量明细(按拉长任务数降序)")
    private List<PersonQuality> persons;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单个人员的排期质量")
    public static class PersonQuality {
        @Schema(description = "人员姓名")
        private String name;
        @Schema(description = "任务数")
        private int taskCount;
        @Schema(description = "拉长任务数")
        private int stretchedCount;
        @Schema(description = "钉住任务数")
        private int pinnedCount;
        @Schema(description = "总工时(人天)")
        private BigDecimal workload;
    }
}
