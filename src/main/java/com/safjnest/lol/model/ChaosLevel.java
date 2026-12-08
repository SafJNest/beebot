package com.safjnest.lol.model;

public enum ChaosLevel {
    STANDARD,
    SPICY,
    EXTREME,
    UNHINGED;

    public boolean usesSnapshot() {
        return this != UNHINGED;
    }
}
