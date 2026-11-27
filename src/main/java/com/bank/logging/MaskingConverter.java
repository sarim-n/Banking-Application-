package com.bank.logging;

import ch.qos.logback.classic.pattern.MessageConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

/**
 * Logback message converter that automatically sanitizes all log messages before output,
 * redacting passwords, tokens, authorization headers, and credit card numbers.
 */
public class MaskingConverter extends MessageConverter {

    private final LogSanitizer sanitizer = LogSanitizer.getDefault();

    @Override
    public String convert(ILoggingEvent event) {
        String msg = super.convert(event);
        if (msg == null || msg.isEmpty()) {
            return msg;
        }
        return sanitizer.sanitizeText(msg);
    }
}
