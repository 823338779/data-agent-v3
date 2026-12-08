package com.dataagent.runtime.hook;

import java.util.List;
import java.util.function.UnaryOperator;

import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import org.springframework.ai.chat.messages.AssistantMessage;

/** Hook 的状态更新参与 checkpoint；运行身份从 RunnableConfig 获取，不保存在共享组件中。 */
public interface Hook {
    String MESSAGES = "messages";
    /** 显式写入业务状态，可使用与系统同名的键而不改变系统状态。 */
    String BUSINESS_DATA = "businessData";
    String MODEL_OPTIONS = "modelOptions";

    String getName();

    default int getOrder() { return 0; }

    default List<ModelInterceptor> getModelInterceptors() { return List.of(); }

    default List<ToolInterceptor> getToolInterceptors() { return List.of(); }

    /** 配置时先聚合完整回复，再过滤和发布流式输出。 */
    default List<UnaryOperator<AssistantMessage>> getStreamingOutputFilters() { return List.of(); }
}
