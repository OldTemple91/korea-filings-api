package com.dartintel.api.ingestion;

/**
 * DART answered, but there is no usable body for this filing. Any other
 * failure of the document call is transient and worth retrying.
 */
public class DartDocumentAbsentException extends IllegalStateException {

    private final boolean mayAppearLater;

    public DartDocumentAbsentException(String message, boolean mayAppearLater) {
        super(message);
        this.mayAppearLater = mayAppearLater;
    }

    /** A fresh filing is listed before its document can be downloaded. */
    public boolean mayAppearLater() {
        return mayAppearLater;
    }
}
