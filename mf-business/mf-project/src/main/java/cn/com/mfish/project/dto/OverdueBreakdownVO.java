package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;
import java.util.Map;

/**
 * @description: 逾期与风险明细汇总视图对象（供 AI 分析三类超时的分布与卡点）
 * 三类超时与前端统一口径：
 *  - scheduleOverdue 研发结束日超期（到/过结束日仍未交付）
 *  - planOverdue 排计划超期（研发结束日 > 归属版本截止日）
 *  - testNodeOverdue 转测超期（已过版本转测节点日仍开发中）
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "逾期与风险明细汇总(供AI分析, 紧凑无明细)")
public class OverdueBreakdownVO {

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "统计范围内的需求总数")
    private int totalRequirements;

    @Schema(description = "研发结束日超期数(到/过结束日仍未交付)")
    private int scheduleOverdueCount;

    @Schema(description = "排计划超期数(结束日超出归属版本截止日)")
    private int planOverdueCount;

    @Schema(description = "转测超期数(已过转测节点仍开发中)")
    private int testNodeOverdueCount;

    @Schema(description = "至少命中一类超时的需求数(去重)")
    private int anyOverdueCount;

    @Schema(description = "按版本分组的超时数(版本代号->数量)，口径=三类超时任一命中的需求去重数。数值与界面'超时需求'卡片一致(因转测超期已与界面同口径)")
    private Map<String, Integer> overdueByIteration;

    @Schema(description = "按状态分组的超时数(状态->数量)")
    private Map<String, Integer> overdueByStatus;

    @Schema(description = "超时需求TOP列表(按超时天数降序, 上限30条, 供AI定位卡点)")
    private List<OverdueItem> topOverdue;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单条超时需求摘要")
    public static class OverdueItem {
        @Schema(description = "需求编号")
        private Integer reqNo;
        @Schema(description = "功能路径(一级>二级>三级)")
        private String featurePath;
        @Schema(description = "版本号")
        private String versionCode;
        @Schema(description = "状态")
        private String status;
        @Schema(description = "研发结束日(yyyy-MM-dd)")
        private String devEndDate;
        @Schema(description = "命中的超时类型(逗号分隔)")
        private String overdueTypes;
        @Schema(description = "超时天数(研发结束日距今, 正数)")
        private int overdueDays;
    }
}
