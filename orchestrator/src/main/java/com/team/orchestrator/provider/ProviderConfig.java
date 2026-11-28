package com.team.orchestrator.provider;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

@Configuration
public class ProviderConfig {

    @Bean
    RestClient providerRestClient(@Value("${orchestrator.mocks-url}") String baseUrl,
                                  @Value("${orchestrator.connect-timeout-ms}") int connectMs,
                                  @Value("${orchestrator.read-timeout-ms}") int readMs) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(connectMs);
        factory.setReadTimeout(readMs);
        return RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
    }
}
