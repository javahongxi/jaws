package org.hongxi.jaws.store;

/**
 * Outcome of a pull. NO_NEW_MSG is the normal long-polling timeout answer;
 * NO_MATCHED_MSG means new units were scanned but a tag subscription excluded
 * every one of them — distinct from "nothing new", and its nextBeginOffset still
 * advances past the scanned region so the consumer does not rescan it;
 * OFFSET_ILLEGAL means the requested offset is outside the queue range;
 * NOT_LEASED means the caller does not hold the queue's live lease — it either
 * never attached or a second consumer has taken the queue over.
 */
public enum PullStatus {
    FOUND,
    NO_NEW_MSG,
    NO_MATCHED_MSG,
    OFFSET_ILLEGAL,
    NOT_LEASED
}