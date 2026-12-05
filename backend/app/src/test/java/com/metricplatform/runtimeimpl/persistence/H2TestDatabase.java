package com.metricplatform.runtimeimpl.persistence;

import com.metricplatform.runtimeimpl.RuntimeImplApplication;
import java.nio.file.Path;
import java.util.UUID;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class H2TestDatabase {
    public static final UUID ADMIN = UUID.fromString("00000000-0000-0000-0000-000000000001");
    public static final String TEST_HASH = "$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK";

    private H2TestDatabase() { }

    public static DriverManagerDataSource dataSource(Path directory) {
        String url = "jdbc:h2:file:" + directory.resolve("agent").toAbsolutePath()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;AUTO_SERVER=TRUE";
        return new DriverManagerDataSource(url, "sa", "");
    }

    public static ConfigurableApplicationContext startApp(Path directory) {
        return new SpringApplicationBuilder(RuntimeImplApplication.class).web(WebApplicationType.NONE)
                .run("--spring.datasource.url=" + dataSource(directory).getUrl(), "--spring.datasource.username=sa",
                        "--spring.datasource.password=", "--spring.config.import=",
                        "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + TEST_HASH);
    }
}
