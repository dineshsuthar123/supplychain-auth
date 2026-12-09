package com.supplychain.productservice.repository;

import com.supplychain.productservice.entity.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import jakarta.persistence.LockModeType;

import java.util.Optional;
import java.util.UUID;

@Repository
public interface UserRepository extends JpaRepository<User, UUID> {
    Optional<User> findByEmail(String email);
    Optional<User> findByUsername(String username);
    Optional<User> findByWalletAddress(String walletAddress);
    Optional<User> findByEmailOrUsername(String email, String username);

    // Every mutation of a user's refresh session must acquire the same row lock.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.id = :id")
    Optional<User> findForSessionUpdateById(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select u from User u where u.email = :identity or u.username = :identity")
    Optional<User> findForSessionUpdateByIdentity(@Param("identity") String identity);
    boolean existsByEmail(String email);
    boolean existsByUsername(String username);
    boolean existsByWalletAddress(String walletAddress);
}
