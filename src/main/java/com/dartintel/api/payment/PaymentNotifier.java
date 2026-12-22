package com.dartintel.api.payment;

import com.dartintel.api.observability.OperatorAlerter;
import com.dartintel.api.payment.dto.FacilitatorSettleResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * Tells the operator about every settled payment through
 * {@link OperatorAlerter}. The payment flow never depends on the
 * webhook being reachable.
 */
@Component
@RequiredArgsConstructor
public class PaymentNotifier {

    private final OperatorAlerter alerter;

    /**
     * Best-effort fire-and-forget notification of a successful
     * settlement. {@link X402SettlementAdvice#persistPaymentLog}
     * calls this AFTER the payment_log row is committed (or after
     * the row failed to commit due to a Postgres outage —
     * {@code reconciliationFailure} flag distinguishes the two so
     * the operator can prioritise the unrecoverable case).
     */
    public void notifySettlement(VerifiedPayment verified,
                                 FacilitatorSettleResponse settle,
                                 BigDecimal amountUsdc,
                                 boolean reconciliationFailure) {
        alerter.send(buildMessage(verified, settle, amountUsdc, reconciliationFailure));
    }

    private static String buildMessage(VerifiedPayment verified,
                                       FacilitatorSettleResponse settle,
                                       BigDecimal amountUsdc,
                                       boolean reconciliationFailure) {
        String alarm = reconciliationFailure
                ? ":rotating_light: payment not confirmed or not recorded — manual reconciliation required"
                : ":moneybag: paid";
        String tx = settle.transaction() != null && !settle.transaction().isBlank()
                ? settle.transaction() : "(missing)";
        String txLink = tx.equals("(missing)") ? tx
                : "https://basescan.org/tx/" + tx;
        return alarm + " | " + amountUsdc.toPlainString() + " USDC | "
                + verified.endpoint() + " | "
                + "payer=" + verified.payer() + " | "
                + "tx=" + txLink;
    }
}
