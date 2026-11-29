package com.buzbuz.smartautoclicker.core.shizuku;

import android.view.Surface;

/**
 * Interface of the service running as the shell user, started by Shizuku. It is only used for the screen capture: it
 * needs to hand a Surface to a process of the shell user, which commands can't do.
 * Every method needs an explicit transaction id (aidl refuses a mix of explicit and implicit ids).
 */
interface IShizukuUserService {

    /** Destroy method, reserved by Shizuku (transaction code 16777114). */
    void destroy() = 16777114;

    /** Mirror the main display into [surface]. @return "" on success, or "ERROR: ..." */
    String createMirror(int width, int height, in Surface surface) = 1;

    void resizeMirror(int width, int height, in Surface surface) = 2;

    void releaseMirror() = 3;

    /** Debug information about the service state. */
    String getStatus() = 4;
}
