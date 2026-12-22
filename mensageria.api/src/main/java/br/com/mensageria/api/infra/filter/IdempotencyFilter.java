package br.com.mensageria.api.infra.filter;

import br.com.mensageria.api.application.IdempotencyService;
import br.com.mensageria.api.infra.entity.IdempotencyKey;
import br.com.mensageria.commons.exceptions.IdempotencyConflictException;
import br.com.mensageria.commons.exceptions.IdempotencyKeyMismatchException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerExceptionResolver;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;

public class IdempotencyFilter extends OncePerRequestFilter {
    private static final Logger log = Logger.getLogger(IdempotencyFilter.class.getName());

    public static final String HEADER = "X-Idempotency-Key";
    public static final String REPLAYED_HEADER = "X-Idempotency-Replayed";
    private static final int MAX_KEY_LENGTH = 255;
    private static final String PROTECTED_PATH = "/api/payment";
    private static final Set<String> PROTECTED_METHODS = Set.of("POST", "DELETE");

    private final IdempotencyService idempotencyService;
    private final HandlerExceptionResolver exceptionResolver;

    public IdempotencyFilter(IdempotencyService idempotencyService, HandlerExceptionResolver exceptionResolver) {
        this.idempotencyService = idempotencyService;
        this.exceptionResolver = exceptionResolver;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !PROTECTED_METHODS.contains(request.getMethod())
                || !request.getRequestURI().startsWith(PROTECTED_PATH);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || !(authentication.getDetails() instanceof Long apiClientId)) {
            // Não autenticado: deixa a autorização do Spring Security rejeitar o request
            filterChain.doFilter(request, response);
            return;
        }

        CachedBodyHttpServletRequest cachedRequest;
        IdempotencyKey record;
        try {
            String key = validateKey(request.getHeader(HEADER));
            cachedRequest = new CachedBodyHttpServletRequest(request);
            String requestHash = hash(request.getMethod(), request.getRequestURI(), cachedRequest.getBody());
            record = idempotencyService.begin(apiClientId, key, requestHash);
        } catch (IllegalArgumentException | IdempotencyConflictException | IdempotencyKeyMismatchException e) {
            // Delega ao GlobalExceptionHandler para manter o formato padrão de erro
            exceptionResolver.resolveException(request, response, null, e);
            return;
        }

        if (record.getStatus() == IdempotencyKey.Status.COMPLETED) {
            replay(record, response);
            return;
        }

        execute(record, cachedRequest, response, filterChain);
    }

    private void execute(IdempotencyKey record, HttpServletRequest request, HttpServletResponse response,
                         FilterChain filterChain) throws ServletException, IOException {
        ContentCachingResponseWrapper wrappedResponse = new ContentCachingResponseWrapper(response);
        try {
            filterChain.doFilter(request, wrappedResponse);
        } catch (IOException | ServletException | RuntimeException e) {
            releaseQuietly(record);
            throw e;
        }

        try {
            int status = wrappedResponse.getStatus();
            if (status < 500) {
                idempotencyService.complete(
                        record,
                        status,
                        wrappedResponse.getContentType(),
                        new String(wrappedResponse.getContentAsByteArray(), StandardCharsets.UTF_8)
                );
            } else {
                // Erro possivelmente transitório: libera a chave para o cliente tentar novamente
                idempotencyService.release(record);
            }
        } catch (RuntimeException e) {
            log.log(Level.SEVERE, "Falha ao persistir resultado da chave de idempotência", e);
            releaseQuietly(record);
        } finally {
            wrappedResponse.copyBodyToResponse();
        }
    }

    private void replay(IdempotencyKey record, HttpServletResponse response) throws IOException {
        byte[] body = record.getResponseBody() == null
                ? new byte[0]
                : record.getResponseBody().getBytes(StandardCharsets.UTF_8);
        response.setStatus(record.getResponseStatus());
        if (record.getResponseContentType() != null) {
            response.setContentType(record.getResponseContentType());
        }
        response.setHeader(REPLAYED_HEADER, "true");
        response.setContentLength(body.length);
        response.getOutputStream().write(body);
    }

    private void releaseQuietly(IdempotencyKey record) {
        try {
            idempotencyService.release(record);
        } catch (RuntimeException e) {
            log.log(Level.SEVERE, "Falha ao liberar chave de idempotência " + record.getId(), e);
        }
    }

    private String validateKey(String key) {
        if (key == null || key.isBlank()) {
            throw new IllegalArgumentException("Header " + HEADER + " é obrigatório");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw new IllegalArgumentException(
                    "Header " + HEADER + " deve possuir no máximo " + MAX_KEY_LENGTH + " caracteres");
        }
        return key;
    }

    private String hash(String method, String uri, byte[] body) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(method.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            digest.update(uri.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '\n');
            digest.update(body);
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 indisponível", e);
        }
    }
}
