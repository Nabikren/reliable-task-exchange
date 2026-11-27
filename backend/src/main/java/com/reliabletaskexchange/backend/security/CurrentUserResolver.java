package com.reliabletaskexchange.backend.security;

import com.reliabletaskexchange.backend.user.DemoUser;
import com.reliabletaskexchange.backend.user.DemoUserRepository;
import com.reliabletaskexchange.backend.user.Role;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * Определяет внутреннего пользователя по аутентификации. Владелец задания берётся только отсюда и никогда
 * не из тела запроса.
 */
@Component
public class CurrentUserResolver {

    public record AuthenticatedUser(long id, String username, Role role) {
    }

    private final DemoUserRepository users;

    public CurrentUserResolver(DemoUserRepository users) {
        this.users = users;
    }

    public AuthenticatedUser resolve(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            throw new AccessDeniedException("Not authenticated");
        }
        DemoUser user = users.findByUsername(authentication.getName())
                .filter(DemoUser::isEnabled)
                .orElseThrow(() -> new AccessDeniedException("Authenticated principal has no internal account"));
        return new AuthenticatedUser(user.getId(), user.getUsername(), user.getRole());
    }
}
