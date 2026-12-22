package br.com.mensageria.api.infra.repository;

import br.com.mensageria.api.infra.entity.IdempotencyKey;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKey, UUID> {
    @Query("SELECT i FROM IdempotencyKey i WHERE i.apiClientId.id = :apiClientId AND i.idempotencyKey = :idempotencyKey")
    Optional<IdempotencyKey> findByApiClientIdAndIdempotencyKey(@Param("apiClientId") Long apiClientId,
                                                                @Param("idempotencyKey") String idempotencyKey);

    @Modifying
    @Query("DELETE FROM IdempotencyKey i WHERE i.expiresAt < :now")
    int deleteExpired(@Param("now") OffsetDateTime now);
}
