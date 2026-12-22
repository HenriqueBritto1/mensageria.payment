package br.com.mensageria.commons.exceptions;

public class PaymentStateConflictException extends RuntimeException {
    public PaymentStateConflictException(String message) {
        super(message);
    }
}
