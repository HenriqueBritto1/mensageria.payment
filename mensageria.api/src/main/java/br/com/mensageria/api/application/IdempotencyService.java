package br.com.mensageria.api.application;

import br.com.mensageria.api.infra.entity.IdempotencyKey;
import br.com.mensageria.api.infra.repository.IdempotencyKeyRepository;
import br.com.mensageria.commons.exceptions.IdempotencyConflictException;
import br.com.mensageria.commons.exceptions.IdempotencyKeyMismatchException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Optional;
import java.util.logging.Logger;

/**
 * Controla o ciclo de vida das chaves de idempotência:
 * PROCESSING (reservada) -> COMPLETED (resposta salva para replay) ou removida (liberada para retry).
 *
 * Os métodos de escrita NÃO são transacionais de propósito: cada chamada ao repositório
 * comita sozinha, para que a reserva fique visível imediatamente a requests concorrentes
 * e para que uma violação de unique constraint não aborte uma transação compartilhada.
 */
@Service
public class IdempotencyService {
    private static final Logger log = Logger.getLogger(IdempotencyService.class.getName());
    private static final Duration TTL = Duration.ofHours(24);

    @Autowired
    private IdempotencyKeyRepository repository;

    public IdempotencyKey begin(Long apiClientId, String key, String requestHash) {
        Optional<IdempotencyKey> existing = repository.findByApiClientIdAndIdempotencyKey(apiClientId, key);
        if (existing.isPresent()) {
            IdempotencyKey record = existing.get();
            if (record.getExpiresAt().isAfter(OffsetDateTime.now())) {
                return validateExisting(record, requestHash);
            }
            repository.delete(record);
        }

        OffsetDateTime now = OffsetDateTime.now();
        IdempotencyKey record = new IdempotencyKey();
        record.setApiClientId(apiClientId);
        record.setIdempotencyKey(key);
        record.setRequestHash(requestHash);
        record.setStatus(IdempotencyKey.Status.PROCESSING);
        record.setCreatedAt(now);
        record.setExpiresAt(now.plus(TTL));

        try {
            return repository.saveAndFlush(record);
        } catch (DataIntegrityViolationException e) {
            return repository.findByApiClientIdAndIdempotencyKey(apiClientId, key)
                    .map(r -> validateExisting(r, requestHash))
                    .orElseThrow(() -> new IdempotencyConflictException(
                            "Requisição com esta chave de idempotência já está em processamento"));
        }
    }

    public void complete(IdempotencyKey record, int status, String contentType, String body) {
        record.setStatus(IdempotencyKey.Status.COMPLETED);
        record.setResponseStatus(status);
        record.setResponseContentType(contentType);
        record.setResponseBody(body);
        repository.save(record);
    }

    public void release(IdempotencyKey record) {
        repository.deleteById(record.getId());
    }

    @Scheduled(cron = "0 0 * * * *")
    @Transactional
    public void purgeExpired() {
        int removed = repository.deleteExpired(OffsetDateTime.now());
        if (removed > 0) {
            log.info("Chaves de idempotência expiradas removidas: " + removed);
        }
    }

    private IdempotencyKey validateExisting(IdempotencyKey record, String requestHash) {
        if (!record.getRequestHash().equals(requestHash)) {
            throw new IdempotencyKeyMismatchException(
                    "Chave de idempotência já utilizada com um payload diferente");
        }
        if (record.getStatus() == IdempotencyKey.Status.PROCESSING) {
            throw new IdempotencyConflictException(
                    "Requisição com esta chave de idempotência já está em processamento");
        }
        return record;
    }
}
