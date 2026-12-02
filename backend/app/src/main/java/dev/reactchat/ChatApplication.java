package dev.reactchat;

import dev.tool.CurrentTimeTool;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 单用户对话服务的启动入口。 */
@SpringBootApplication(scanBasePackageClasses = {ChatApplication.class, CurrentTimeTool.class})
public class ChatApplication {
    public static void main(String[] args) {
        SpringApplication.run(ChatApplication.class, args);
    }
}
