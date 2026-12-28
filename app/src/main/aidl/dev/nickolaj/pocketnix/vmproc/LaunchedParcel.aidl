package dev.nickolaj.pocketnix.vmproc;

/** Launched, field by field. */
@JavaDerive(equals=true)
parcelable LaunchedParcel {
    String gpu;
    boolean gpuAsked;
    boolean gpuRefused;
    boolean guestRam;
    boolean virtioSnd;
    int memoryMb;
    int cpus;
}
