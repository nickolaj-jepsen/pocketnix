package dev.nickolaj.pocketnix.vmproc;

import dev.nickolaj.pocketnix.vmproc.LaunchedParcel;

/** The VM's state, and what VmEngine says beside it. */
@JavaDerive(equals=true)
parcelable VmStatusParcel {
    const int STOPPED = 0;
    const int STARTING = 1;
    const int RUNNING = 2;
    const int FAILED = 3;

    int state;

    /** Why, when FAILED. */
    @nullable String failure;

    /** The last launch's, null before one. */
    @nullable LaunchedParcel launched;
    int guestReboots;

    /** The host's process. Ending it ends the VM. */
    int pid;
}
