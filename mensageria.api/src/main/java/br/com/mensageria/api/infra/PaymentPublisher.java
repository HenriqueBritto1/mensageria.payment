package br.com.mensageria.api.infra;

import br.com.mensageria.commons.dto.PaymentReceiveDTO;
import br.com.mensageria.commons.exceptions.MessagingUnavailableException;
import br.com.mensageria.commons.exceptions.PaymentError;
import org.springframework.amqp.AmqpException;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;


@Component
public class PaymentPublisher {
    private final static String ROUTING_KEY= "payment.validated";
    private static final String EXCHANGE_NAME = "mensageria-payment-exchange";
    private static final String ROUTING_KEY_NOTIFICATION = "payment.notification";
    private static final String ROUTING_KEY_CANCEL="payment.cancel";
    private static final String ROUTING_KEY_REFUND="payment.refund";

    private ObjectMapper mapper = new ObjectMapper();
    private final RabbitTemplate rabbitTemplate;

    public PaymentPublisher(RabbitTemplate rabbitTemplate) {
        this.rabbitTemplate = rabbitTemplate;
    }

    public void publishPayment(String json){
        send(ROUTING_KEY, json);
    }

    public void publishCancel(String correlationId){
        send(ROUTING_KEY_CANCEL, correlationId);
    }

    public void publishRefund(String correlationId){
        send(ROUTING_KEY_REFUND, correlationId);
    }

    public PaymentReceiveDTO publishAndReceive(String correlationId){
        try {
            Object response = rabbitTemplate.convertSendAndReceive(EXCHANGE_NAME, ROUTING_KEY_NOTIFICATION, correlationId);
            return mapper.readValue((String) response, PaymentReceiveDTO.class);
        }catch (Exception e){
            throw new PaymentError("Erro ao buscar Pagamento");
        }
    }

    private void send(String routingKey, String payload) {
        try {
            rabbitTemplate.convertAndSend(EXCHANGE_NAME, routingKey, payload);
        } catch (AmqpException e) {
            throw new MessagingUnavailableException("Fila de processamento indisponível, tente novamente", e);
        }
    }
}
