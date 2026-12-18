package org.simplejavamail.api.mailer;

import org.junit.jupiter.api.Test;
import org.simplejavamail.api.email.Email;

import java.lang.reflect.Parameter;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MailerParameterNamesTest {
    @Test
    void receiptMethodRetainsPublicParameterNames() throws NoSuchMethodException {
        final Parameter[] parameters = Mailer.class.getMethod("sendMailAndGetReceipt", Email.class, boolean.class).getParameters();

        assertEquals("email", parameters[0].getName());
        assertEquals("async", parameters[1].getName());
    }
}
