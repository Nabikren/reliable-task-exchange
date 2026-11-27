package com.reliabletaskexchange.backend.security;

import com.reliabletaskexchange.backend.user.Role;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;

/**
 * Разграничение ролей выполняется сервером. На этапе C01 — stateless HTTP Basic поверх BCrypt-хешей из БД;
 * способ входа для UI будет выбран вместе с пользовательскими сценариями.
 */
@Configuration(proxyBeanMethods = false)
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain apiSecurity(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable()) // нет cookie-сессий: stateless API с явной аутентификацией
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/api/health", "/actuator/health", "/actuator/health/**")
                        .permitAll()
                        // C05: service-to-service callback результатов внешней системы (внутренняя сеть
                        // Compose); пользовательская аутентификация к нему не применяется.
                        .requestMatchers(HttpMethod.POST, "/api/external/results").permitAll()
                        .requestMatchers("/api/initiator/**").hasRole(Role.INITIATOR.name())
                        .requestMatchers("/api/operator/**").hasRole(Role.OPERATOR.name())
                        .anyRequest().authenticated())
                .httpBasic(basic -> basic.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
    }
}
