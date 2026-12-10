package com.safjnest.lol.queue.job;

public enum JobWait {
    NONE, CHILDREN, CALLBACK, DEPENDENCY, RATE_LIMIT, RETRY_BACKOFF, DEDUPLICATED
}
