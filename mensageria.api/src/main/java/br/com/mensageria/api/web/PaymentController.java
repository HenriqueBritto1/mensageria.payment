package br.com.mensageria.api.web;

import br.com.mensageria.api.application.PaymentService;
import br.com.mensageria.api.application.dto.PaymentRequestDTO;
import br.com.mensageria.api.application.dto.PaymentResponseDTO;
import br.com.mensageria.commons.dto.PaymentReceiveDTO;
import br.com.mensageria.api.infra.filter.IdempotencyFilter;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/payment")
public class PaymentController {

    @Autowired
    private PaymentService paymentService;

    @PostMapping
    @Parameter(in = ParameterIn.HEADER, name = IdempotencyFilter.HEADER, required = true,
            description = "Chave única por operação. Reenvios com a mesma chave retornam a resposta original.")
    @Operation(summary = "Realizar pagamento", description = "Valida, grava e envia o pagamento para processamento assíncrono. Acompanhe o resultado pelo GET.")
    public ResponseEntity<PaymentResponseDTO> payment(@RequestBody @Valid PaymentRequestDTO pagamento){
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(paymentService.makePayment(pagamento));
    }

    @GetMapping("/{transactionId}")
    @Operation(summary = "Verificar pagamento", description = "Verifica informações do pagamento e status atual")
    public ResponseEntity<PaymentReceiveDTO> verifyOrder(@PathVariable String transactionId){
        return ResponseEntity.ok(paymentService.verifyOrder(transactionId));
    }

    @DeleteMapping("/{transactionId}")
    @Parameter(in = ParameterIn.HEADER, name = IdempotencyFilter.HEADER, required = true,
            description = "Chave única por operação. Reenvios com a mesma chave retornam a resposta original.")
    @Operation(summary = "Cancelar pagamento", description = "Solicita o cancelamento de forma assíncrona. Acompanhe o resultado pelo GET.")
    public ResponseEntity<PaymentResponseDTO> cancelOrder(@PathVariable String transactionId){
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(paymentService.cancelOrder(transactionId));
    }

    @PostMapping("/refund/{transactionId}")
    @Parameter(in = ParameterIn.HEADER, name = IdempotencyFilter.HEADER, required = true,
            description = "Chave única por operação. Reenvios com a mesma chave retornam a resposta original.")
    @Operation(summary = "Reembolsar pagamento", description = "Solicita o reembolso total de forma assíncrona. Acompanhe o resultado pelo GET.")
    public ResponseEntity<PaymentResponseDTO> refundTransaction(@PathVariable String transactionId){
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(paymentService.refund(transactionId));
    }
}
