package org.nexus.db;

/**
 * Cached-block account replay failed for a deterministic reason (missing
 * ancestor state or non-replayable transaction). This is not a storage
 * outage and must not enter the storage-retry outbox.
 */
public class CachedBlockReplayException extends IllegalStateException {

    public CachedBlockReplayException(String message) {
        super(message);
    }
}
