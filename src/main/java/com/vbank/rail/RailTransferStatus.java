package com.vbank.rail;

/**
 * CREATED: started with the provider, waiting for the user or the provider.
 * COMPLETED: the money moved and the ledger was posted. FAILED and CANCELLED moved nothing.
 */
public enum RailTransferStatus {
    CREATED, COMPLETED, FAILED, CANCELLED;

    public boolean isFinal() {
        return this != CREATED;
    }
}
