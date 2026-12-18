package dev.nickolaj.pocketnix.vmproc;

import android.os.ParcelFileDescriptor;
import dev.nickolaj.pocketnix.vmproc.GuestRamParcel;
import dev.nickolaj.pocketnix.vmproc.HostNoticeParcel;
import dev.nickolaj.pocketnix.vmproc.IVmClient;
import dev.nickolaj.pocketnix.vmproc.VmSettingsParcel;

/**
 * The process that holds the local VM, as the app's main process sees it. Both ship in one APK, so
 * there are no versions. A call that fails throws IllegalStateException with the message.
 */
interface IVmHost {
    /**
     * As VmEngine.start, on the engine called engineId: nothing while its VM is up. False when the
     * process is about to end, as it does after each VM: the one that follows it takes the start.
     */
    boolean start(String engineId, in VmSettingsParcel settings);

    /** Takes client in place of any before it, and tells it the state at once. */
    void attach(IVmClient client);

    /** As VmEngine.forceStop. */
    oneway void forceStop();

    /** A new connection to the guest's agent. Throws when the guest doesn't answer. */
    ParcelFileDescriptor dial();

    /** The RAM the running VM is on, null where no other process can map it. */
    @nullable GuestRamParcel guestRam();

    /**
     * One end of a stream socket on the VM's console: output to read, input to write. With replay it
     * starts with the output recorded so far. A reader that stalls loses it.
     */
    ParcelFileDescriptor console(boolean replay);

    /** What the host's notification says, and whether it keeps the phone awake. */
    oneway void setNotice(in HostNoticeParcel notice);
}
