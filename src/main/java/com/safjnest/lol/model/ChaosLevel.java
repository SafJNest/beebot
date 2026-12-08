package com.safjnest.lol.model;

public enum ChaosLevel {
    STANDARD,
    SPICY,
    EXTREME,
    UNHINGED,
    TROLL;

    public boolean usesSnapshot() {
        return this == STANDARD || this == SPICY || this == EXTREME;
    }
}
