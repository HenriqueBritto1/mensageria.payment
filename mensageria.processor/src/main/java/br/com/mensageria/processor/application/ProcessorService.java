package br.com.mensageria.processor.application;

import br.com.mensageria.commons.exceptions.*;
import br.com.mensageria.processor.application.dto.*;
import br.com.mensageria.commons.dto.PaymentValidatedDTO;

import br.com.mensageria.processor.application.mappers.MercadoPagoMapper;
import br.com.mensageria.processor.application.mappers.PaymentMapper;
import br.com.mensageria.processor.infra.entity.Payment;
import br.com.mensageria.commons.enums.PaymentStatus;
import br.com.mensageria.processor.infra.entity.PaymentRequest;
import br.com.mensageria.processor.infra.repository.PaymentRequestRepository;
import com.google.gson.Gson;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import br.com.mensageria.processor.infra.repository.PaymentRepository;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.logging.Logger;

@Service
public class ProcessorService {
    private final static Logger log = Logger.getLogger(ProcessorService.class.getName());

    public static final String QUEUE_CREATE = "payment.validated";
    public static final String QUEUE_CANCEL = "payment.cancel";
    public static final String QUEUE_REFUND = "payment.refund";

    private static final int MAX_REASON_LENGTH = 255;

    @Value("${mercado-pago.token}")
    private String TOKEN;

    private final static String url = "https://api.mercadopago.com/";

    @Autowired
    private PaymentRequestRepository paymentRequestRepository;

    @Autowired
    private PaymentRepository payRepo;

    private final ObjectMapper mapper = new ObjectMapper();

    private final Gson gson = new Gson();

    private final PaymentMapper paymentMapper = new PaymentMapper();

    private final MercadoPagoMapper mercadoMapper = new MercadoPagoMapper();

    @Transactional
    public void process(String msg) {
        PaymentValidatedDTO dto = gson.fromJson(msg, PaymentValidatedDTO.class);

        PaymentRequest request = paymentRequestRepository.findByCorrelationId(dto.correlationId())
                .orElseThrow(() -> new PaymentNotFound("Pagamento ainda não encontrado na base"));
        if (request.getStatus() != PaymentStatus.PENDING) {
            log.info("Criação ignorada, pagamento já processado. Id: " + request.getId());
            return;
        }
        log.info("Processando order ID: " + request.getId());

        try {
            HttpResponse<String> response = send(request("v1/orders")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(
                            mercadoMapper.montarMercadoPagoRequest(dto, request))))
                    .header("X-Idempotency-Key", request.getId().toString())
                    .build());
            tratar(response);

            MercadoPagoResponseDTO responseMercado = gson.fromJson(response.body(), MercadoPagoResponseDTO.class);

            Payment entity = payRepo.findByCorrelationId(request.getCorrelationId()).orElseGet(Payment::new);
            entity.setStatus(PaymentStatus.PROCESSING);
            entity.setOrderId(responseMercado.id());
            entity.setExternalReference(request.getExternalReference());
            entity.setAmount(request.getAmount());
            entity.setCurrency(request.getCurrency());
            entity.setCreatedAt(OffsetDateTime.now());
            entity.setCallbackUrl(request.getCallbackUrl());
            entity.setMerchantId(request.getMerchantId());
            entity.setCorrelationId(request.getCorrelationId());
            entity.setTransactionId(responseMercado.transactions().payments().getFirst().id());
            payRepo.save(entity);

            request.setStatus(PaymentStatus.PROCESSING);
            request.setRejectedReason(null);
            request.setUpdatedAt(OffsetDateTime.now());
            paymentRequestRepository.save(request);
            log.info("Order criada com sucesso! Id: " + request.getId());
        } catch (IllegalArgumentException | InvalidTokenException | PermissionNotAllowed | PaymentNotFound
                 | ApiRuleException e) {
            log.warning("Criação recusada. Id: " + request.getId() + " - " + e.getMessage());
            failCreation(request, e.getMessage());
        }
    }

    public Object verify(String msg) {
        String correlationId = gson.fromJson(msg, String.class);

        PaymentRequest pay = paymentRequestRepository.findByCorrelationId(correlationId)
                .orElseThrow(() -> new PaymentNotFound("Pagamento não encontrado na base de dados"));
        Payment entity = payRepo.findByCorrelationId(correlationId).orElse(null);
        if (entity == null) {
            return mapper.writeValueAsString(paymentMapper.montarReceiveDTO(pay));
        }

        HttpResponse<String> response = send(request("v1/orders/" + entity.getOrderId()).GET().build());
        tratar(response);

        MercadoPagoResponseDTO responseMercado = gson.fromJson(response.body(), MercadoPagoResponseDTO.class);
        PaymentStatus status = PaymentStatus.valueOf(responseMercado.status().toUpperCase());

        entity.setStatus(status);
        entity.setUpdatedAt(OffsetDateTime.now());
        payRepo.save(entity);

        if (!isOperationInFlight(pay.getStatus())) {
            pay.setStatus(status);
            pay.setUpdatedAt(OffsetDateTime.now());
            paymentRequestRepository.save(pay);
        }
        return mapper.writeValueAsString(paymentMapper.montarReceiveDTO(pay, entity, responseMercado));
    }

    @Transactional
    public void cancel(String msg) {
        String correlationId = gson.fromJson(msg, String.class);
        PaymentRequest entity = findInFlight(correlationId, PaymentStatus.CANCEL_REQUESTED);
        if (entity == null) {
            return;
        }
        try {
            Payment payment = payRepo.findByCorrelationId(correlationId)
                    .orElseThrow(() -> new PaymentNotFound("Pagamento não encontrado na base de dados"));
            log.info("Cancelando order ID: " + entity.getId());

            HttpResponse<String> response = send(request("v1/orders/" + payment.getOrderId() + "/cancel")
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .header("X-Idempotency-Key", correlationId + "-cancel")
                    .build());
            tratar(response);

            var dto = gson.fromJson(response.body(), MercadoPagoResponseDTO.class);
            finishOperation(entity, payment, PaymentStatus.valueOf(dto.status().toUpperCase()));
            log.info("Order cancelada com sucesso! Id: " + entity.getId());
        } catch (IllegalArgumentException | InvalidTokenException | PermissionNotAllowed | PaymentNotFound
                 | ApiRuleException e) {
            log.warning("Cancelamento recusado. Id: " + entity.getId() + " - " + e.getMessage());
            failOperation(entity, e.getMessage());
        }
    }

    @Transactional
    public void refund(String msg) {
        String correlationId = gson.fromJson(msg, String.class);
        PaymentRequest paymentRequest = findInFlight(correlationId, PaymentStatus.REFUND_REQUESTED);
        if (paymentRequest == null) {
            return;
        }
        try {
            Payment entity = payRepo.findByCorrelationId(correlationId)
                    .orElseThrow(() -> new PaymentNotFound("Pagamento não encontrado na base de dados"));
            log.info("Reembolsando order ID: " + paymentRequest.getId());

            RefundRequestDTO refundRequest = new RefundRequestDTO(List.of(
                    new TransactionRequestDTO(entity.getTransactionId(), entity.getAmount().toString())));

            HttpResponse<String> response = send(request("v1/orders/" + entity.getOrderId() + "/refund")
                    .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(refundRequest)))
                    .header("X-Idempotency-Key", correlationId + "-refund")
                    .build());
            tratar(response);

            var responseDTO = gson.fromJson(response.body(), MercadoPagoRefundResponseDTO.class);
            finishOperation(paymentRequest, entity, PaymentStatus.valueOf(responseDTO.status().toUpperCase()));
            log.info("Order reembolsada com sucesso! Id: " + paymentRequest.getId());
        } catch (IllegalArgumentException | InvalidTokenException | PermissionNotAllowed | PaymentNotFound
                 | ApiRuleException e) {
            log.warning("Reembolso recusado. Id: " + paymentRequest.getId() + " - " + e.getMessage());
            failOperation(paymentRequest, e.getMessage());
        }
    }

    public void recordExhausted(String queue, String payload, Throwable cause) {
        Throwable root = cause;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String reason = "Falha após esgotar as tentativas: " + root.getMessage();

        if (QUEUE_CREATE.equals(queue)) {
            String correlationId = gson.fromJson(payload, PaymentValidatedDTO.class).correlationId();
            paymentRequestRepository.findByCorrelationId(correlationId)
                    .filter(request -> request.getStatus() == PaymentStatus.PENDING)
                    .ifPresent(request -> failCreation(request, reason));
        } else if (QUEUE_CANCEL.equals(queue) || QUEUE_REFUND.equals(queue)) {
            paymentRequestRepository.findByCorrelationId(gson.fromJson(payload, String.class))
                    .filter(request -> isOperationInFlight(request.getStatus()))
                    .ifPresent(request -> failOperation(request, reason));
        }
    }

    private PaymentRequest findInFlight(String correlationId, PaymentStatus requested) {
        PaymentRequest request = paymentRequestRepository.findByCorrelationId(correlationId).orElse(null);
        if (request == null || request.getStatus() != requested) {
            log.info("Operação ignorada, pagamento não está em " + requested + ". correlationId: " + correlationId);
            return null;
        }
        return request;
    }

    private void finishOperation(PaymentRequest request, Payment payment, PaymentStatus status) {
        payment.setStatus(status);
        payment.setUpdatedAt(OffsetDateTime.now());
        payRepo.save(payment);

        request.setStatus(status);
        request.setRejectedReason(null);
        request.setUpdatedAt(OffsetDateTime.now());
        paymentRequestRepository.save(request);
    }

    private void failCreation(PaymentRequest request, String reason) {
        request.setStatus(PaymentStatus.FAILED);
        request.setRejectedReason(truncate(reason));
        request.setUpdatedAt(OffsetDateTime.now());
        paymentRequestRepository.save(request);
    }

    private void failOperation(PaymentRequest request, String reason) {
        PaymentStatus previous = payRepo.findByCorrelationId(request.getCorrelationId())
                .map(Payment::getStatus)
                .orElse(PaymentStatus.FAILED);
        request.setStatus(previous);
        request.setRejectedReason(truncate(reason));
        request.setUpdatedAt(OffsetDateTime.now());
        paymentRequestRepository.save(request);
    }

    private boolean isOperationInFlight(PaymentStatus status) {
        return status == PaymentStatus.CANCEL_REQUESTED || status == PaymentStatus.REFUND_REQUESTED;
    }

    private String truncate(String reason) {
        return reason != null && reason.length() > MAX_REASON_LENGTH ? reason.substring(0, MAX_REASON_LENGTH) : reason;
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder()
                .uri(URI.create(url + path))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + TOKEN);
    }

    HttpResponse<String> send(HttpRequest request) {
        try {
            HttpResponse<String> response = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                    .send(request, HttpResponse.BodyHandlers.ofString());
            log.info(request.method() + " " + request.uri().getPath() + " - Response status: " + response.statusCode());
            return response;
        } catch (IOException e) {
            log.severe("Erro ao integrar com a API: " + e.getMessage());
            throw new RuntimeException(e.getMessage());
        } catch (InterruptedException e) {
            log.severe("Erro ao integrar com a API: " + e.getMessage());
            Thread.currentThread().interrupt();
            throw new RuntimeException(e.getMessage());
        }
    }

    private void tratar(HttpResponse<String> response) {
        int statusCode = response.statusCode();
        String detail = " (HTTP " + statusCode + "): " + response.body();
        switch (statusCode) {
            case 200, 201, 204 -> {}
            case 400 -> throw new IllegalArgumentException("Parâmetro inválido" + detail);
            case 401 -> throw new InvalidTokenException("Token inválido" + detail);
            case 403 -> throw new PermissionNotAllowed("Acesso negado ao recurso" + detail);
            case 404 -> throw new PaymentNotFound("Order não encontrada" + detail);
            case 409 -> throw new ApiRuleException("Ação bloqueada por regra" + detail);
            case 422 -> throw new ApiRuleException("Requisição não processável" + detail);
            case 423 -> throw new ResourceLocked("Chave de idempotência bloqueada");
            case 429 -> throw new RequestLimitExceeded("Limite de requisições excedido");
            default -> throw new RuntimeException("Chamada a API falhou (HTTP " + statusCode + ")");
        }
    }
}
