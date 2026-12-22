package com.vbank.ledger;

/**
 * TRANSFER moves money between two customers; FUNDING credits test money from the FUNDING system account;
 * PAYIN credits money a payment rail collected, from that rail's system account (e.g. PAYPAL).
 * A withdrawal is three steps: PAYOUT holds the money (customer to PAYOUT_HOLD) before the rail is asked to pay;
 * then PAYOUT_SENT (hold to the rail's account) once the rail paid, or PAYOUT_RETURNED (hold back to the customer)
 * if it did not.
 * A currency conversion is two FX postings, one per currency, through the FX system account of each currency.
 */
public enum TransactionType { TRANSFER, FUNDING, PAYIN, PAYOUT, PAYOUT_SENT, PAYOUT_RETURNED, FX }
