package cn.com.mfish.common.ai.frontend;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 工具调用产生的内联图片（base64 data URI）暂存器。
 * <p>
 * MCP / HTTP 工具返回文本中内嵌的 base64 图片（如验证码图片），
 * LLM 通常不会原样复述到最终答复里，因此在工具结果提取阶段把图片抽取出来按 sessionId 暂存，
 * 待助手文本流结束后由 {@code BaseAssistant} / {@code Executor} 以 Markdown 图片形式补发给前端，
 * 前端 markdown-it 允许 {@code data:image/(gif|png|jpeg|webp)} 直接渲染为 {@code <img>}。
 * </p>
 */
public class ToolImageHolder {

    /** sessionId -> Markdown 图片片段列表 */
    private static final Map<String, List<String>> IMAGES = new ConcurrentHashMap<>();

    private ToolImageHolder() {
    }

    /**
     * 暂存一张图片（Markdown 形式：{@code ![alt](data:image/...;base64,...)}）
     */
    public static void addImage(String sessionId, String markdownImage) {
        if (sessionId == null || sessionId.isEmpty() || markdownImage == null || markdownImage.isEmpty()) {
            return;
        }
        IMAGES.computeIfAbsent(sessionId, k -> Collections.synchronizedList(new ArrayList<>())).add(markdownImage);
    }

    /**
     * 取出并移除当前会话暂存的所有图片（一次请求结束时调用）
     */
    public static List<String> drainImages(String sessionId) {
        if (sessionId == null || sessionId.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> images = IMAGES.remove(sessionId);
        if (images == null || images.isEmpty()) {
            return Collections.emptyList();
        }
        synchronized (images) {
            return new ArrayList<>(images);
        }
    }

    /**
     * 清理会话残留图片（请求结束/出错时调用）
     */
    public static void clear(String sessionId) {
        if (sessionId != null && !sessionId.isEmpty()) {
            IMAGES.remove(sessionId);
        }
    }
}
