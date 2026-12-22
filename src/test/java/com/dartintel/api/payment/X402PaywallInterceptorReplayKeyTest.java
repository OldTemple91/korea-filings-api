package com.dartintel.api.payment;

import com.dartintel.api.payment.dto.PaymentPayload;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class X402PaywallInterceptorReplayKeyTest {

    @ParameterizedTest
    @ValueSource(strings = {"0xab12", "0xAB12", "0XaB12", "ab12", " 0xab12 "})
    void spellingsOfOneNonceShareAKey(String nonce) {
        PaymentPayload payload = mock(PaymentPayload.class, RETURNS_DEEP_STUBS);
        when(payload.payload().authorization().nonce()).thenReturn(nonce);

        assertThat(X402PaywallInterceptor.replayKey(payload, "raw")).isEqualTo("nonce:0xab12");
    }
}
