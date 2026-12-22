package com.dartintel.api.api;

/** By-ticker found nothing to deliver, so the call must not be charged. */
public class NoFilingsException extends RuntimeException {

    public NoFilingsException(String ticker) {
        super("No filings on record for ticker " + ticker);
    }
}
