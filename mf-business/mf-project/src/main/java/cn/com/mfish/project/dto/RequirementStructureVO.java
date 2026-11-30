package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * @description: 需求结构与范围汇总视图对象（供 AI 分析模块/功能层级分布、工时集中度）
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "需求结构与范围汇总(供AI分析, 紧凑无明细)")
public class RequirementStructureVO {

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "纳入统计的需求总数")
    private int totalRequirements;

    @Schema(description = "总工时(人天)")
    private BigDecimal totalWorkload;

    @Schema(description = "模块分布(模块->需求数)")
    private Map<String, Integer> moduleDistribution;

    @Schema(description = "一级功能分布(一级功能->需求数)")
    private Map<String, Integer> level1Distribution;

    @Schema(description = "优先级分布(优先级->需求数)")
    private Map<String, Integer> priorityDistribution;

    @Schema(description = "工时TOP10需求(按workload降序, 供AI识别范围集中点)")
    private List<TopRequirement> topWorkload;

    @Schema(description = "模块工时分布(模块->人天)")
    private Map<String, BigDecimal> workloadByModule;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单条高工时需求摘要")
    public static class TopRequirement {
        @Schema(description = "需求编号")
        private Integer reqNo;
        @Schema(description = "功能路径(一级>二级>三级)")
        private String featurePath;
        @Schema(description = "模块")
        private String module;
        @Schema(description = "工时(人天)")
        private BigDecimal workload;
        @Schema(description = "状态")
        private String status;
    }
}
