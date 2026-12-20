package com.tagokoder.identity.infra.out.persistence.jpa;

import org.springframework.data.jpa.repository.JpaRepository;

import com.tagokoder.identity.infra.out.persistence.jpa.entity.SessionEntity;

public interface SpringDataSessionJpa extends JpaRepository<SessionEntity, java.util.UUID>  {
    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select s from sessions s where s.sessionId = :id")
    java.util.Optional<SessionEntity> findForUpdate(@org.springframework.data.repository.query.Param("id") java.util.UUID id);
}
