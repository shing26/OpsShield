package com.opspilot.store.it;

import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * OS-B PG16 真栈用例的共用装配：数据源与 Flyway 配置必须与 {@code application.yml} 同口径
 * （{@code classpath:db/migration}、{@code baseline-on-migrate=true}、{@code baseline-version=1}、
 * {@code validate-on-migrate=true}），否则真栈证据会被「换了一套迁移参数」污染。
 */
final class PostgresItSupport {

    private PostgresItSupport() {
    }

    static DataSource dataSource(PostgreSQLContainer pg) {
        DriverManagerDataSource ds = new DriverManagerDataSource();
        ds.setDriverClassName(pg.getDriverClassName());
        ds.setUrl(pg.getJdbcUrl());
        ds.setUsername(pg.getUsername());
        ds.setPassword(pg.getPassword());
        return ds;
    }

    static Flyway flyway(DataSource ds) {
        return Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .validateOnMigrate(true)
                .load();
    }
}
