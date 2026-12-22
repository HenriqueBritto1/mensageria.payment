package br.com.mensageria.commons.exceptions;

public class MessagingUnavailableException extends RuntimeException {
    public MessagingUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
