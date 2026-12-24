/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.delegate;

/** An implementation must claim the click, both rolling windows and the payment legs atomically. */
public interface SettlementRepository {
    enum Decision {
        WAITING,
        RESERVED,
        DUPLICATE,
        EXPIRED,
        OUT_OF_BUDGET,
        PAYOUT_LIMIT,
    }

    Decision tryClaimSettlement(String offerId) throws Exception;
}
