package dev.nickolaj.pocketnix.vmproc

/** The way to the process that holds the local VM: a binding to its service, which starts it. One binding at a time. */
internal interface HostPort {
    /** What comes of a binding, on any thread. */
    interface Events {
        fun onUp(host: IVmHost)

        /** The process ended, or there's no reaching it. This binding brings no [onUp] that counts after that. */
        fun onDown()
    }

    /** Binds, and tells [events] of it. Never throws: what can't be bound is an [Events.onDown]. */
    fun bind(events: Events)

    /** Lets go, so that a process without a VM may end. Nothing without a binding. */
    fun unbind()
}
