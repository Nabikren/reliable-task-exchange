package com.reliabletaskexchange.backend.security;

import com.reliabletaskexchange.backend.user.DemoUser;
import com.reliabletaskexchange.backend.user.DemoUserRepository;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class DemoUserDetailsService implements UserDetailsService {

    private final DemoUserRepository repository;
    private final DemoUsersProperties properties;

    public DemoUserDetailsService(DemoUserRepository repository, DemoUsersProperties properties) {
        this.repository = repository;
        this.properties = properties;
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetails loadUserByUsername(String username) {
        if (!properties.enabled()) {
            throw new UsernameNotFoundException("Demo users are disabled");
        }
        DemoUser user = repository.findByUsername(username)
                .orElseThrow(() -> new UsernameNotFoundException("Unknown user"));
        return User.withUsername(user.getUsername())
                .password(user.getPasswordHash())
                .authorities(user.getRole().authority())
                .disabled(!user.isEnabled())
                .build();
    }
}
