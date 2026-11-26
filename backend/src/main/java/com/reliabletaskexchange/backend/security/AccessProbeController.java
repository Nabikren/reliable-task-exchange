package com.reliabletaskexchange.backend.security;

import java.util.List;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Технические endpoint этапа C01, доказывающие серверное разграничение ролей.
 * Бизнес-операции появятся в следующих задачах.
 */
@RestController
public class AccessProbeController {

    private static final String ROLE_PREFIX = "ROLE_";

    public record CurrentUser(String username, List<String> roles) {
    }

    public record AccessProbe(String area, String username) {
    }

    @GetMapping("/api/me")
    public CurrentUser me(Authentication authentication) {
        List<String> roles = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(authority -> authority.startsWith(ROLE_PREFIX)) // Spring Security 7 добавляет FACTOR_*
                .map(authority -> authority.substring(ROLE_PREFIX.length()))
                .sorted()
                .toList();
        return new CurrentUser(authentication.getName(), roles);
    }

    @GetMapping("/api/initiator/access-probe")
    public AccessProbe initiatorArea(Authentication authentication) {
        return new AccessProbe("INITIATOR", authentication.getName());
    }

    @GetMapping("/api/operator/access-probe")
    public AccessProbe operatorArea(Authentication authentication) {
        return new AccessProbe("OPERATOR", authentication.getName());
    }
}
