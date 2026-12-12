package com.dataagent.sandbox;

import com.dataagent.model.sandbox.SandboxK8sProperties;
import com.dataagent.model.sandbox.SandboxStorageProperties;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** K8s 沙箱客户端与任务执行器装配，随沙箱功能启用。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SandboxStorageProperties.class, SandboxK8sProperties.class})
@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")
public class SandboxConfiguration {

    @Bean(destroyMethod = "close")
    KubernetesClient sandboxKubernetesClient(SandboxK8sProperties properties) throws IOException {
        Config config = properties.getKubeconfig() == null || properties.getKubeconfig().isBlank()
                ? Config.autoConfigure(null)
                : Config.fromKubeconfig(Files.readString(Path.of(properties.getKubeconfig())));
        config.setRequestTimeout(10000);
        config.setRequestRetryBackoffLimit(0);
        return new KubernetesClientBuilder().withConfig(config).build();
    }
}
