package com.datagent;

import com.datagent.agent.AgentDefinition;
import com.datagent.tool.ConvertTimezoneTool;
import com.datagent.tool.CurrentTimeTool;
import com.datagent.tool.MemoryTool;
import com.datagent.tool.asset.PlatformAssetTool;
import com.datagent.tool.git.EditModelFilesTool;
import com.datagent.tool.git.ListDirectoryTool;
import com.datagent.tool.git.ReadFileTool;
import java.io.IOException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;

/** Data Agent 的 Spring Boot 启动入口。 */
@SpringBootApplication
public class DataAgentApplication {

    /** 为对话工具和平台账号绑定提供统一的 UTC 时钟。 */
    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    AgentDefinition agentDefinition(@Value("${agent.model.name}") String model,
                                    @Value("classpath:prompts/general-system.md") Resource prompt,
                                    CurrentTimeTool time, ConvertTimezoneTool zone, MemoryTool memory,
                                    ListDirectoryTool list, ReadFileTool read, EditModelFilesTool edit,
                                    List<PlatformAssetTool> assets) throws IOException {
        // 时间与记忆共用；环境问答可以查资产，建模会话可以写入自己的任务分支。
        List<ToolCallback> common = List.of(ToolCallbacks.from(time, zone, memory));
        List<ToolCallback> qa = new ArrayList<>(common);
        qa.add(list.callback(false));
        qa.add(read.callback(false));
        assets.forEach(asset -> qa.add(asset.callback()));
        List<ToolCallback> modeling = new ArrayList<>(common);
        modeling.add(list.callback(true));
        modeling.add(read.callback(true));
        modeling.add(edit.callback());
        return new AgentDefinition(model, prompt, qa, modeling);
    }

    public static void main(String[] args) {
        // 启动 Spring 容器和内嵌 Web 服务。
        SpringApplication.run(DataAgentApplication.class, args);
    }
}
