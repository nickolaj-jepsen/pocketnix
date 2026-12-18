package dev.nickolaj.pocketnix.vmproc;

/** What the host's notification shows. */
@JavaDerive(equals=true)
parcelable HostNoticeParcel {
    String text;

    /** The guest's name. */
    String name;

    /** With a Stop button. */
    boolean stoppable;

    /** Why the phone is kept awake, null when it needn't be. */
    @nullable String wake;
}
