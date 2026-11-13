package com.vbank.ledger;

/**
 * TRANSFER moves money between two customers; FUNDING credits test money from the FUNDING system account;
 * PAYIN credits money a payment rail collected, from that rail's system account (e.g. PAYPAL).
 */
public enum TransactionType { TRANSFER, FUNDING, PAYIN }
