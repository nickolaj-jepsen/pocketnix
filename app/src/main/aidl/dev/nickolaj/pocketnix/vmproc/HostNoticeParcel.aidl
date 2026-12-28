package dev.nickolaj.pocketnix.vmproc;

/** What the host's notification shows. */
@JavaDerive(equals=true)
parcelable HostNoticeParcel {
    String title;
    String text;

    /** The guest's name. */
    String name;

    /** The label of the button that stops the guest, null for none. */
    @nullable String stop;

    /** Why the phone is kept awake, null when it needn't be. */
    @nullable String wake;
}
