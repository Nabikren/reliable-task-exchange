package com.reliabletaskexchange.backend.result;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
public class ResultConfig {

    @Bean
    @ConditionalOnMissingBean
    ResultArrivalProbe resultArrivalProbe() {
        return ResultArrivalProbe.NONE;
    }
}
