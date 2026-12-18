package dev.nickolaj.pocketnix.vmproc;

import android.os.ParcelFileDescriptor;

/** Guest RAM another process can map: bytes of it, from the guest-physical address base. */
parcelable GuestRamParcel {
    ParcelFileDescriptor memory;
    long base;
    long bytes;
}
