package cn.com.mfish.project.service;

import cn.com.mfish.common.core.web.PageResult;
import cn.com.mfish.common.core.web.Result;
import cn.com.mfish.project.entity.PmIteration;
import cn.com.mfish.project.entity.PmIterationTestNode;
import com.baomidou.mybatisplus.spring.service.IService;

import java.util.List;

/**
 * @description: 迭代版本
 * @author: mfish
 * @date: 2026-10-12
 * @version: V2.4.1
 */
public interface PmIterationService extends IService<PmIteration> {

    /**
     * 查询迭代列表(包含各版本关联的多节点转测列表及自动解析计算的跨月标签)
     *
     * @return 迭代列表
     */
    Result<List<PmIteration>> queryList();

    /**
     * 分页查询迭代列表(版本管理弹窗无限滚动用, 默认每页10条, 按研发开始时间倒序取最新)
     * 支持状态/关键字/研发起止日期/归档等后端过滤。
     *
     * @param req 分页与过滤参数
     * @return 分页后的迭代列表(含转测节点与跨月标签)
     */
    Result<PageResult<PmIteration>> queryPageList(cn.com.mfish.project.req.ReqIterationPage req);

    /**
     * 通过id或版本号查询迭代详情
     *
     * @param idOrCode 迭代ID或版本号
     * @return 迭代详情
     */
    Result<PmIteration> queryByIdOrCode(String idOrCode);

    /**
     * 新增迭代(含子表转测节点)
     *
     * @param iteration 迭代对象
     * @return 添加结果
     */
    Result<PmIteration> addIteration(PmIteration iteration);

    /**
     * 编辑迭代(包含子表转测节点的新增与删除同步)
     *
     * @param iteration 迭代对象
     * @return 编辑结果
     */
    Result<PmIteration> editIteration(PmIteration iteration);

    /**
     * 通过id删除迭代版本(连同转测节点)
     *
     * @param id 迭代ID
     * @return 删除结果
     */
    Result<Boolean> deleteIteration(String id);

    /**
     * 为指定迭代添加转测节点
     *
     * @param iterationId 迭代ID
     * @param node        转测节点
     * @return 添加结果
     */
    Result<PmIterationTestNode> addTestNode(String iterationId, PmIterationTestNode node);

    /**
     * 移除批次转测节点
     *
     * @param nodeId 转测节点ID
     * @return 删除结果
     */
    Result<Boolean> deleteTestNode(String nodeId);

    /**
     * 为迭代版本追加附件元信息(需求文档插入文件时绑定版本附件, 已存在 fileKey 不重复追加)
     *
     * @param iterationId 迭代ID
     * @param fileKey     存储文件唯一标识
     * @param name        原始文件名
     * @param size        文件大小(字节)
     * @param type        文件类型(MIME 或扩展名)
     * @return 更新后的迭代版本
     */
    Result<PmIteration> addAttachment(String iterationId, String fileKey, String name, long size, String type);

    /**
     * 归档迭代版本(不新增字段, 以状态"已发布"作为归档标记;
     * 仅更新状态, 不触及子表转测节点)
     *
     * @param id 迭代ID
     * @return 归档结果
     */
    Result<Boolean> archiveIteration(String id);

    /**
     * 取消归档迭代版本(状态回退为"进行中")
     *
     * @param id 迭代ID
     * @return 取消归档结果
     */
    Result<Boolean> unarchiveIteration(String id);
}
