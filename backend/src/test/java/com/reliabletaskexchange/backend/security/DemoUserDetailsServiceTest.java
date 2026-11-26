package com.reliabletaskexchange.backend.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.reliabletaskexchange.backend.user.DemoUser;
import com.reliabletaskexchange.backend.user.DemoUserRepository;
import com.reliabletaskexchange.backend.user.Role;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

class DemoUserDetailsServiceTest {

    private final DemoUserRepository repository = mock(DemoUserRepository.class);

    @Test
    void demoUsersAreUnavailableUnlessExplicitlyEnabled() {
        var service = new DemoUserDetailsService(repository, new DemoUsersProperties(false));
        assertThatThrownBy(() -> service.loadUserByUsername("operator"))
                .isInstanceOf(UsernameNotFoundException.class);
        verifyNoInteractions(repository);
    }

    @Test
    void mapsStoredRoleToSpringAuthority() {
        when(repository.findByUsername("operator")).thenReturn(Optional.of(
                new DemoUser(2L, "operator", "{bcrypt}hash", Role.OPERATOR, "Демо-оператор", true, Instant.EPOCH)));
        var service = new DemoUserDetailsService(repository, new DemoUsersProperties(true));

        UserDetails details = service.loadUserByUsername("operator");

        assertThat(details.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_OPERATOR");
        assertThat(details.isEnabled()).isTrue();
    }

    @Test
    void unknownUserIsRejected() {
        when(repository.findByUsername("nobody")).thenReturn(Optional.empty());
        var service = new DemoUserDetailsService(repository, new DemoUsersProperties(true));
        assertThatThrownBy(() -> service.loadUserByUsername("nobody")).isInstanceOf(UsernameNotFoundException.class);
    }
}
