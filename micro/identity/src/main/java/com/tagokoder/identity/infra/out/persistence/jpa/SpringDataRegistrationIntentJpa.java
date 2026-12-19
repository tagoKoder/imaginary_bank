
package com.tagokoder.identity.infra.out.persistence.jpa;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.tagokoder.identity.infra.out.persistence.jpa.entity.RegistrationIntentEntity;

public interface SpringDataRegistrationIntentJpa
        extends JpaRepository<RegistrationIntentEntity, UUID> {

    @EntityGraph(attributePaths = {"kycObjects"})
    Optional<RegistrationIntentEntity>
    findTopByEmailIgnoreCaseOrderByUpdatedAtDesc(
            String email
    );

    /**
     * Actualización atómica: una sola solicitud gana.
     */
    @Modifying(flushAutomatically = true)
    @Query("""
        UPDATE RegistrationIntentEntity r
           SET r.identityId = :identityId,
               r.updatedAt = :updatedAt
         WHERE r.id = :registrationId
           AND r.identityId IS NULL
           AND r.state = 'KYC_CONFIRMED'
        """)
    int linkIdentityIfUnassigned(
            @Param("registrationId") UUID registrationId,
            @Param("identityId") UUID identityId,
            @Param("updatedAt") Instant updatedAt
    );
}
