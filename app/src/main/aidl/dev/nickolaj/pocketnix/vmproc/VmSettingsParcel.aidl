package dev.nickolaj.pocketnix.vmproc;

/** VmSettings, field by field. */
@JavaDerive(equals=true)
parcelable VmSettingsParcel {
    int memoryMb;
    int cpus;
    boolean network;
    boolean gpu;
    boolean audio;
    boolean guestRam;
    boolean gui;
}
