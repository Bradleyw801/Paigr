package com.textrelay.relay.shell;

import android.os.ParcelFileDescriptor;

/**
 * What Paigr Relay asks of its helper. Android keeps the sound of a phone call from every app; its own shell user (the
 * one "adb" works as) may reach it, and Shizuku, which you start and allow, runs the helper as that user. This list is
 * all it can be asked to do.
 */
interface ICallShell {
    /** Shizuku ends the helper with this; the number is its own. */
    void destroy() = 16777114;

    /** Lets Paigr Relay follow this phone's calls, answer and place them. What was done, a line each. */
    String prepare() = 1;

    /**
     * Opens the sound of the call this phone is in: packets of 10 ms, 16-bit mono at 16 kHz. What's read is the caller;
     * what's written, the caller hears. Closing it ends it. `way`: CallTap.DIRECT or CallTap.REDIRECT.
     */
    ParcelFileDescriptor open(int way) = 2;

    void close() = 3;

    /** Ends the call this phone is in: one another device was having when Paigr Relay itself stopped. */
    void hangUp() = 4;

    /** How the sound is doing, in figures: for the check on Paigr Relay's Calls screen. */
    String about() = 5;
}
