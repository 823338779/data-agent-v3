package dev.reactchat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** 每次生成在独立的无网络、只读容器内执行，只交换输入 JSON 和输出文件。 */
final class OfficeSandbox {
    private static final int MAX_OUTPUT_BYTES = 2 * 1024 * 1024;

    static byte[] render(String input) throws IOException, InterruptedException {
        String container = "react-chat-office-" + UUID.randomUUID();
        Path request = Files.createTempFile("react-chat-office-", ".json");
        try {
            Files.writeString(request, input);
            Path output = Files.createTempFile("react-chat-office-", ".bin");
            try {
                Process docker = new ProcessBuilder("docker", "run", "--rm", "--pull=never", "--name", container,
                        "--network=none", "--read-only", "--cap-drop=ALL", "--security-opt=no-new-privileges",
                        "--memory=192m", "--cpus=1", "--pids-limit=32", "-i", "react-chat-office:1")
                        .redirectInput(request.toFile()).redirectOutput(output.toFile())
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start();
                try {
                    if (!docker.waitFor(30, TimeUnit.SECONDS)) {
                        throw new IOException("沙箱执行超时");
                    }
                    if (docker.exitValue() != 0 || Files.size(output) == 0 || Files.size(output) > MAX_OUTPUT_BYTES) {
                        throw new IOException("沙箱未返回有效文件，Docker 退出码 " + docker.exitValue());
                    }
                    return Files.readAllBytes(output);
                } finally {
                    if (docker.isAlive()) {
                        docker.destroyForcibly().waitFor(5, TimeUnit.SECONDS);
                        Process cleanup = new ProcessBuilder("docker", "rm", "-f", container)
                                .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                        if (!cleanup.waitFor(5, TimeUnit.SECONDS)) cleanup.destroyForcibly();
                    }
                }
            } finally {
                Files.deleteIfExists(output);
            }
        } finally {
            Files.deleteIfExists(request);
        }
    }

    private OfficeSandbox() { }
}
