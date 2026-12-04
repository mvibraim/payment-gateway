package com.example.gateway.unit;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.example.gateway.BankResult;
import com.example.gateway.SimulatedBank;
import org.junit.jupiter.api.Test;

class SimulatedBankOutcomeTest {

    @Test
    void lastDigitOneIsDeclined() {
        assertEquals(BankResult.DECLINED, SimulatedBank.outcomeFor("4111111111111111"));
    }

    @Test
    void anyOtherLastDigitIsAuthorized() {
        for (char digit : "0235789".toCharArray()) {
            assertEquals(BankResult.AUTHORIZED, SimulatedBank.outcomeFor("411111111111111" + digit));
        }
    }

    @Test
    void lastDigitSixIsAuthorizedAfterADelay() {
        assertEquals(BankResult.AUTHORIZED, SimulatedBank.outcomeFor("4111111111111116"));
    }

    @Test
    void lostReplyAndNeverReceivedCardsEventuallyGetAnAuthorization() { // ADR-0004: digits 3 and 4
        assertEquals(BankResult.AUTHORIZED, SimulatedBank.outcomeFor("4111111111111113"));
        assertEquals(BankResult.AUTHORIZED, SimulatedBank.outcomeFor("4111111111111114"));
    }
}
