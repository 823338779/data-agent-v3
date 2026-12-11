package com.dataagent.sandbox;

import com.dataagent.model.config.ExportStorageProperties;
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

/** K8s 沙箱客户端与任务执行器装配，随 Excel 导出功能启用。 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ExportStorageProperties.class, SandboxK8sProperties.class})
@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")
public class SandboxConfiguration {

    @Bean(destroyMethod = "close")
    KubernetesClient sandboxKubernetesClient(SandboxK8sProperties properties) throws IOException {
        if (properties.getKubeconfig() != null && !properties.getKubeconfig().isBlank()) {
            String kubeconfigContent = Files.readString(Path.of(properties.getKubeconfig()));
            Config config = Config.fromKubeconfig(kubeconfigContent);
            return new KubernetesClientBuilder().withConfig(config).build();
        }
        return new KubernetesClientBuilder().build();
    }

    @Bean
    SandboxJobRunner sandboxJobRunner(KubernetesClient sandboxKubernetesClient, SandboxK8sProperties k8sProperties,
            ExportStorageProperties storageProperties) {
        return new KubernetesJobSandboxRunner(sandboxKubernetesClient, k8sProperties, storageProperties);
    }
}
