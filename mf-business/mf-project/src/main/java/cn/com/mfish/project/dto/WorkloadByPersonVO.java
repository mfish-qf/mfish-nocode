package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.math.BigDecimal;
import java.util.List;

/**
 * @description: 人员工时与负载汇总视图对象（供 AI 分析人效 / 转派建议）
 * 数据来源 pm_dev_schedule（一行=需求×人员×岗位），按人员聚合；不含需求明细大字段。
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "人员工时与负载汇总(供AI分析, 紧凑无明细)")
public class WorkloadByPersonVO {

    @Schema(description = "统计月份(yyyy-MM)，仅按月统计时返回；按月统计会纳入该月所有排期(含已归档版本)")
    private String month;

    @Schema(description = "统计起始日(yyyy-MM-dd)，实际生效范围")
    private String startDate;

    @Schema(description = "统计截止日(yyyy-MM-dd)，实际生效范围")
    private String endDate;

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "纳入统计的人数")
    private int personCount;

    @Schema(description = "总排期工时(人天, 各明细workload求和)")
    private BigDecimal totalWorkload;

    @Schema(description = "人均工时(人天)")
    private BigDecimal avgWorkload;

    @Schema(description = "按前后端角色分组的工时(角色->人天)")
    private java.util.Map<String, BigDecimal> workloadByRole;

    @Schema(description = "各人员负载明细(按工时降序)")
    private List<PersonLoad> persons;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单个人员负载")
    public static class PersonLoad {
        @Schema(description = "人员姓名")
        private String name;
        @Schema(description = "总工时(人天)")
        private BigDecimal workload;
        @Schema(description = "任务数(排期明细行数)")
        private int taskCount;
        @Schema(description = "前端工时(人天)")
        private BigDecimal frontendWorkload;
        @Schema(description = "后端工时(人天)")
        private BigDecimal backendWorkload;
        @Schema(description = "负载标记: overloaded(过载)/normal(正常)/idle(空闲)")
        private String loadLevel;
    }
}
