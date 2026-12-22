package br.com.mensageria.api.infra.repository;

import br.com.mensageria.api.infra.entity.PaymentRequest;
import br.com.mensageria.commons.enums.PaymentStatus;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface PaymentRequestRepository extends JpaRepository<PaymentRequest, Long> {
    Optional<PaymentRequest> findById(UUID uuid);
    PaymentRequest findDistinctById(UUID id);

    @Query(value = "SELECT p.count FROM payment_request p ORDER BY p.count DESC LIMIT 1", nativeQuery = true)
    Optional<Integer> findLast();

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("UPDATE PaymentRequest p SET p.status = :newStatus, p.rejectedReason = :rejectedReason, p.updatedAt = :now "
            + "WHERE p.id = :id AND p.status = :expected")
    int transitionStatus(@Param("id") UUID id,
                         @Param("expected") PaymentStatus expected,
                         @Param("newStatus") PaymentStatus newStatus,
                         @Param("rejectedReason") String rejectedReason,
                         @Param("now") OffsetDateTime now);
}
