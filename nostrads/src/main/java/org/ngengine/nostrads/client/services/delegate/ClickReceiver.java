/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.client.services.delegate;

import org.ngengine.platform.AsyncTask;

/** Both implementations authorize a confirmation against the original signed bid and accepted offer. */
public interface ClickReceiver {
    String confirmationRevision(String author, String creative, String offerId) throws Exception;
    AsyncTask<String> getClickConfirmationSecret(String bidId, String offerId);
    void confirmClick(String bidId, String offerId) throws Exception;
}
