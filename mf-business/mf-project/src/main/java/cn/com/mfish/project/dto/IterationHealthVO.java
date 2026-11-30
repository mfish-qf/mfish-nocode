package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;

/**
 * @description: 版本健康度看板汇总视图对象（供 AI 分析各版本进度/风险）
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "版本健康度看板汇总(供AI分析, 紧凑无明细)")
public class IterationHealthVO {

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "纳入统计的版本数")
    private int iterationCount;

    @Schema(description = "各版本健康度明细(按开始日期升序)")
    private List<IterationHealth> iterations;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单个版本健康度")
    public static class IterationHealth {
        @Schema(description = "版本ID")
        private String id;
        @Schema(description = "版本号")
        private String code;
        @Schema(description = "版本名称")
        private String name;
        @Schema(description = "版本状态")
        private String status;
        @Schema(description = "管理周期开始(yyyy-MM-dd)")
        private String startDate;
        @Schema(description = "管理周期结束(yyyy-MM-dd)")
        private String endDate;
        @Schema(description = "发版日(yyyy-MM-dd)")
        private String releaseDate;
        @Schema(description = "需求总数")
        private int requirementTotal;
        @Schema(description = "已完成需求数(进度100%)")
        private int requirementDone;
        @Schema(description = "完成率(0-1, 两位小数)")
        private double completionRate;
        @Schema(description = "逾期需求数(与界面isScheduleOverdue同口径)")
        private int overdueCount;
        @Schema(description = "转测节点数")
        private int testNodeCount;
        @Schema(description = "距离最近里程碑天数(转测/发版, 已过为负数; 无为null)")
        private Integer daysToNearestMilestone;
        @Schema(description = "健康度标记: healthy(健康)/warning(预警)/risk(风险)/done(已完成)")
        private String healthLevel;
    }
}
