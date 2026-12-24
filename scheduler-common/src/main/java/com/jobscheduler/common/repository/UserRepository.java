package com.jobscheduler.common.repository;

import com.jobscheduler.common.domain.Role;
import com.jobscheduler.common.domain.User;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

public interface UserRepository extends JpaRepository<User, UUID> {

    /** Written out because a derived "IgnoreCase" query uses upper(), which the index on lower() cannot serve. */
    @Query("select u from User u where lower(u.username) = lower(:username)")
    Optional<User> findByUsername(String username);

    boolean existsByRole(Role role);
}
