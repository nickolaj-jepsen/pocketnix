package dev.nickolaj.pocketnix.vmproc;

import dev.nickolaj.pocketnix.vmproc.VmSettingsParcel;
import dev.nickolaj.pocketnix.vmproc.VmStatusParcel;

/** The app's main process, as the process that holds the VM sees it. */
interface IVmClient {
    /** The VM's state, in order, each change as it happens. */
    oneway void onState(in VmStatusParcel status);

    /** The settings for a launch: asked at each, a guest reboot's too. */
    VmSettingsParcel settings();
}
