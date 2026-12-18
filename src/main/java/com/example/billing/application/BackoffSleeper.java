package com.example.billing.application;

import java.time.Duration;

@FunctionalInterface
public interface BackoffSleeper {

    void sleep(Duration duration) throws InterruptedException;
}
