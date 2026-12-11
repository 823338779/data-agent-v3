package com.dataagent.persistence.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

final class MutableClock extends Clock {
    private Instant current;

    MutableClock(Instant initial) {
        this.current = initial;
    }

    void advance(Duration delta) {
        this.current = this.current.plus(delta);
    }

    @Override
    public ZoneOffset getZone() {
        return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(java.time.ZoneId zone) {
        return this;
    }

    @Override
    public Instant instant() {
        return current;
    }
}
