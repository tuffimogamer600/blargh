package com.buzbuz.smartautoclicker.core.shizuku;

import android.view.Surface;

/**
 * Interface of the service running as the shell user, started by Shizuku.
 * Every method must stay thread safe: binder threads call them concurrently.
 * Every method needs an explicit transaction id (aidl refuses a mix of explicit and implicit ids).
 */
interface IShizukuUserService {

    /** Destroy method, reserved by Shizuku (transaction code 16777114). */
    void destroy() = 16777114;

    // ---- Touch injection ----

    /**
     * Prepare the touch injection.
     * @param backend 0 for raw touchscreen events (sendevent style), 1 for Android system input events.
     * @return a human readable description of the active backend, prefixed with "ERROR:" on failure.
     */
    String initTouch(int backend) = 1;

    /** Size (in the current rotation) and rotation (Surface.ROTATION_*) of the display the touches are made on. */
    void setScreen(int width, int height, int rotation) = 2;

    /** Apply a frame of pointer events: groups of 4 ints (pointerKey, action[0=down,1=move,2=up], x, y). */
    void touch(in int[] events) = 3;

    /** Lift every pointer put down by this service. */
    void releaseAllTouches() = 4;

    // ---- Screen capture ----

    /** Mirror the main display into [surface]. @return "" on success, or "ERROR: ..." */
    String createMirror(int width, int height, in Surface surface) = 5;

    void resizeMirror(int width, int height, in Surface surface) = 6;

    void releaseMirror() = 7;

    // ---- Accessibility service ----

    /** Enable the accessibility service if the system disabled it. @return true if something had to be changed. */
    boolean enableAccessibilityService(String flattenedComponent) = 8;

    /** Periodically enable the accessibility service whenever it gets disabled. */
    void startAccessibilityWatchdog(String flattenedComponent, long intervalMs) = 9;

    void stopAccessibilityWatchdog() = 10;

    /** Debug information about the service state. */
    String getStatus() = 11;
}
