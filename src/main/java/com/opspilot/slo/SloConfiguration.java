package com.opspilot.slo;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * SLO 领域包的装配（ADR-0055）。
 *
 * <p>{@link SloProperties} 在这里注册而不是改 {@code OpsPilotApplication}：本期 Allowed paths
 * 只到本包，启动类的 {@code @EnableConfigurationProperties} 清单不动。非法配置与非法
 * Prometheus URL 都在**启动期**失败（{@link HttpPrometheusClient} 构造器校验环回），
 * 不等到第一次打开看板才失败。
 */
@Configuration
@EnableConfigurationProperties(SloProperties.class)
public class SloConfiguration {

    @Bean
    public PrometheusClient prometheusClient(SloProperties props) {
        return new HttpPrometheusClient(props);
    }

    @Bean
    public SloService sloService(PrometheusClient client, SloProperties props) {
        return new SloService(client, props);
    }
}
