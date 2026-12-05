package com.metricplatform.runtimeimpl.persistence;

import java.nio.file.Path;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

public final class H2TestDatabase {
    public static final String TEST_HASH = "$2a$12$abcdefghijklmnopqrstuuP0xDwGQNGXK9BeQKhkn9X8REjG0fPKK";

    private H2TestDatabase() { }

    public static DriverManagerDataSource dataSource(Path directory) {
        String url = "jdbc:h2:file:" + directory.resolve("agent").toAbsolutePath()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;AUTO_SERVER=TRUE";
        return new DriverManagerDataSource(url, "sa", "");
    }

}
