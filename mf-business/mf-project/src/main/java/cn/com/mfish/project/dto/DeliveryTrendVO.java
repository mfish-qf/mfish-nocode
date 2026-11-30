package cn.com.mfish.project.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.util.List;

/**
 * @description: 交付趋势与吞吐汇总视图对象（供 AI 分析交付节奏 / WIP / 周期时长）
 * @author: mfish
 */
@Data
@Accessors(chain = true)
@Schema(description = "交付趋势与吞吐汇总(供AI分析, 紧凑无明细)")
public class DeliveryTrendVO {

    @Schema(description = "统计起始日(yyyy-MM-dd)")
    private String startDate;

    @Schema(description = "统计截止日(yyyy-MM-dd)")
    private String endDate;

    @Schema(description = "汇总生成时间")
    private String generatedAt;

    @Schema(description = "统计周数")
    private int weekCount;

    @Schema(description = "累计交付数(状态已上线/已交付)")
    private int totalDelivered;

    @Schema(description = "当前在制WIP(开发中+待评审+待转测)")
    private int currentWip;

    @Schema(description = "平均交付周期(天, 从排期开始到结束的加权平均)")
    private double avgCycleDays;

    @Schema(description = "按周交付趋势(升序)")
    private List<WeekTrend> weeklyTrend;

    @Data
    @Accessors(chain = true)
    @Schema(description = "单周交付趋势")
    public static class WeekTrend {
        @Schema(description = "周起始(周一, yyyy-MM-dd)")
        private String weekStart;
        @Schema(description = "周结束(周日, yyyy-MM-dd)")
        private String weekEnd;
        @Schema(description = "本周交付数(排期结束日落本周且已交付)")
        private int delivered;
        @Schema(description = "本周新开工数(排期开始日落本周)")
        private int started;
        @Schema(description = "本周排期工时合计(人天)")
        private double workload;
    }
}
