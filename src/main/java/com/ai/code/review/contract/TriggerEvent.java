package com.ai.code.review.contract;

/**
 * Provider-neutral review trigger events.
 */
public enum TriggerEvent {
    GITLAB_MR_OPEN,
    GITLAB_MR_UPDATE,
    GITLAB_MR_REOPEN
}
