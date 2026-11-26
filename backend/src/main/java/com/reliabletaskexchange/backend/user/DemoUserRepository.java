package com.reliabletaskexchange.backend.user;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface DemoUserRepository extends JpaRepository<DemoUser, Long> {

    Optional<DemoUser> findByUsername(String username);
}
