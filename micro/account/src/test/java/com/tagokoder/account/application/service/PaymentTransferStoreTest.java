package com.tagokoder.account.application.service;

import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PaymentTransferStoreTest {
    @Test void requiresBoundPaymentReservation() {
        UUID source=UUID.randomUUID(),destination=UUID.randomUUID(),hold=UUID.randomUUID();
        var valid=PaymentTransferStore.fromReserve(source,hold,"USD",new BigDecimal("5.00"),"payment:"+destination,"payment:"+hold+":reserve");
        assertEquals(destination,valid.destination());
        assertThrows(IllegalArgumentException.class,()->PaymentTransferStore.fromReserve(source,hold,"USD",new BigDecimal("5"),"payment:"+destination,"unrelated-key"));
        assertThrows(IllegalArgumentException.class,()->PaymentTransferStore.fromReserve(source,hold,"USD",new BigDecimal("5"),"payment:"+source,"payment:"+hold+":reserve"));
        assertThrows(ArithmeticException.class,()->PaymentTransferStore.fromReserve(source,hold,"USD",new BigDecimal("5.001"),"payment:"+destination,"payment:"+hold+":reserve"));
    }
}
