package client

import "github.com/nickolaj-jepsen/pocketnix/go/internal/protocol"

// JobRun runs the config's job name as run ref, which the caller makes up; how
// it goes arrives through JobStates. Asking again with a ref runs nothing anew.
func (c *Control) JobRun(name, ref string) error {
	_, err := c.request(protocol.Request{Type: protocol.TypeJobRun, Job: name, Ref: ref})
	return err
}

// JobStop stops run ref, whose end arrives through JobStates.
func (c *Control) JobStop(ref string) error {
	_, err := c.request(protocol.Request{Type: protocol.TypeJobStop, Ref: ref})
	return err
}

// JobStates delivers the runs' states, anyone's (the first 16 unread); closed
// when the stream ends.
func (c *Control) JobStates() <-chan protocol.JobState { return c.jobs }
